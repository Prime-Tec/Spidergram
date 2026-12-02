#!/usr/bin/env python3
"""Проверяет и собирает темы Spidergram (.spidertheme). Нужен только Python 3.8+.

    python spidertheme.py check папка_темы       проверить папку с theme.json (или готовый .spidertheme)
    python spidertheme.py pack  папка_темы       проверить и собрать папка_темы.spidertheme
    python spidertheme.py pack  папка_темы -o имя.spidertheme

Правила те же, что в приложении (SpiderThemeFormat.java). Формат описан в SPIDERTHEME.md.
Код выхода: 0 - тема годится, 1 - есть ошибки.
"""
import argparse
import io
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import zipfile

FORMAT = 1
MB = 1 << 20
MAX_ZIP, MAX_UNPACKED, MAX_FILES = 60 * MB, 90 * MB, 80
IMAGES = ('jpg', 'jpeg', 'png', 'webp')
LIMITS = {'json': 256 << 10, 'glsl': 64 << 10, 'agsl': 64 << 10, 'attheme': MB, 'txt': MB, 'md': MB,
          'ttf': 6 * MB, 'otf': 6 * MB, 'mp4': MAX_UNPACKED, 'webm': MAX_UNPACKED,
          'jpg': 12 * MB, 'jpeg': 12 * MB, 'png': 12 * MB, 'webp': 12 * MB}
ICONS = ('send', 'attach', 'emoji', 'keyboard', 'voice', 'video', 'check', 'checkRead', 'halfCheck', 'share', 'reply', 'go', 'error')
TEXTURE_SIDE, TEXTURE_PIXELS = 1024, 8_000_000
NOT_CHAT = ('actionBarDefaultSubmenu', 'dialog', 'undo_', 'chat_attach', 'groupcreate_', 'player_', 'picker_', 'voipgroup_')
IGNORED = {'.git', '.DS_Store', 'Thumbs.db', '__pycache__'}


class ThemeError(Exception):
    pass


def ext(name):
    return name.rsplit('.', 1)[-1].lower() if '.' in name else ''


def is_number(v):
    return isinstance(v, (int, float)) and not isinstance(v, bool)


class Node:
    """Один объект theme.json. Запоминает прочитанные поля, чтобы назвать лишние."""

    def __init__(self, obj, path, files, warnings):
        self.obj, self.path, self.files, self.warnings, self.seen = obj, path, files, warnings, {'comment'}

    def at(self, key):
        return f'{self.path}.{key}' if self.path else key

    def has(self, key):
        return self.obj.get(key) is not None

    def raw(self, key):
        self.seen.add(key)
        if not self.has(key):
            return None
        if not isinstance(self.obj[key], dict):
            raise ThemeError(f'{self.at(key)}: нужен объект {{ … }}')
        return self.obj[key]

    def child(self, key):
        o = self.raw(key)
        return None if o is None else Node(o, self.at(key), self.files, self.warnings)

    def children(self, key, most):
        self.seen.add(key)
        if not self.has(key):
            return []
        v = self.obj[key]
        if not isinstance(v, list):
            raise ThemeError(f'{self.at(key)}: нужен список [ … ]')
        if len(v) > most:
            raise ThemeError(f'{self.at(key)}: не больше {most}')
        for i, o in enumerate(v):
            if not isinstance(o, dict):
                raise ThemeError(f'{self.at(key)}[{i}]: нужен объект {{ … }}')
        return [Node(o, f'{self.at(key)}[{i}]', self.files, self.warnings) for i, o in enumerate(v)]

    def text(self, key, default, most):
        self.seen.add(key)
        if not self.has(key):
            return default
        v = self.obj[key]
        if not isinstance(v, str):
            raise ThemeError(f'{self.at(key)}: нужна строка')
        v = v.strip()
        if len(v) > most:
            raise ThemeError(f'{self.at(key)}: не длиннее {most} знаков')
        return v

    def choice(self, key, default, *options):
        v = self.text(key, default, 100)
        if v not in options:
            what = 'поле обязательно' if v is None else f'нет варианта «{v}»'
            raise ThemeError(f'{self.at(key)}: {what}. Есть: {", ".join(options)}')
        return v

    def bool(self, key, default):
        self.seen.add(key)
        if not self.has(key):
            return default
        if not isinstance(self.obj[key], bool):
            raise ThemeError(f'{self.at(key)}: нужно true или false')
        return self.obj[key]

    @staticmethod
    def _limit(where, v, low, high):
        if not is_number(v):
            raise ThemeError(f'{where}: нужно число')
        if not low <= v <= high:
            raise ThemeError(f'{where}: {v} вне пределов {low:g}…{high:g}')
        return v

    def number(self, key, default, low, high):
        self.seen.add(key)
        return self._limit(self.at(key), self.obj[key], low, high) if self.has(key) else default

    def integer(self, key, default, low, high):
        v = self.number(key, default, low, high)
        if v != int(v):
            raise ThemeError(f'{self.at(key)}: нужно целое число')
        return int(v)

    def numbers(self, key, default, count, low, high):
        self.seen.add(key)
        if not self.has(key):
            return default
        v = self.obj[key]
        if not isinstance(v, list):
            return [self._limit(self.at(key), v, low, high)] * count
        if len(v) != count:
            raise ThemeError(f'{self.at(key)}: нужно чисел: {count}, а не {len(v)}')
        return [self._limit(f'{self.at(key)}[{i}]', x, low, high) for i, x in enumerate(v)]

    def color(self, key, default):
        self.seen.add(key)
        return color(self.at(key), self.obj[key]) if self.has(key) else default

    def colors(self, key, low, high):
        self.seen.add(key)
        v = self.obj.get(key)
        if not isinstance(v, list) or not low <= len(v) <= high:
            raise ThemeError(f'{self.at(key)}: нужен список цветов, от {low} до {high}')
        return [color(f'{self.at(key)}[{i}]', x) for i, x in enumerate(v)]

    def texture(self, name):
        """Картинка пузыря или иконка: остаётся в памяти, поэтому её размер ограничен."""
        if name is not None:
            self.files[name] = 'texture'
        return name

    def _file(self, where, name, extensions):
        if name not in self.files:
            raise ThemeError(f'{where}: в архиве нет файла «{name}»')
        if ext(name) not in extensions:
            raise ThemeError(f'{where}: нужен файл {", ".join(extensions)}, а не «{name}»')
        self.files[name] = self.files.get(name) or True
        return name

    def file(self, key, *extensions):
        name = self.text(key, None, 120)
        return None if name is None else self._file(self.at(key), name, extensions)

    def need(self, key, *extensions):
        name = self.file(key, *extensions)
        if name is None:
            raise ThemeError(f'{self.at(key)}: поле обязательно')
        return name

    def file_list(self, key, most, *extensions):
        self.seen.add(key)
        if not self.has(key):
            return []
        v = self.obj[key]
        if not isinstance(v, list) or len(v) > most:
            raise ThemeError(f'{self.at(key)}: нужен список файлов, не больше {most}')
        return [self._file(f'{self.at(key)}[{i}]', str(x), extensions) for i, x in enumerate(v)]

    def done(self):
        for key in self.obj:
            w = f'{self.at(key)}: такого поля в формате нет, приложение его пропустит'
            if key not in self.seen and w not in self.warnings:
                self.warnings.append(w)


def color(where, v):
    if isinstance(v, str) and re.fullmatch(r'#([0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})', v.strip()):
        return v.strip()
    raise ThemeError(f'{where}: цвет пишется как "#RRGGBB" или "#AARRGGBB", а не {v}')


def alpha(c):
    return int(c[1:3], 16) if len(c) == 9 else 255


def luminance(c):
    c = c[1:]
    c = ''.join(x * 2 for x in c) if len(c) == 3 else c[-6:]
    rgb = [int(c[i:i + 2], 16) / 255 for i in (0, 2, 4)]
    rgb = [x / 12.92 if x <= .04045 else ((x + .055) / 1.055) ** 2.4 for x in rgb]
    return .2126 * rgb[0] + .7152 * rgb[1] + .0722 * rgb[2]


def contrast(a, b):
    a, b = sorted((luminance(a), luminance(b)), reverse=True)
    return (a + .05) / (b + .05)


def check_fill(n):
    kind = n.choice('type', 'solid', 'solid', 'linear', 'radial', 'image', 'shader')
    n.number('opacity', 1, 0, 1)
    n.choice('blend', 'normal', 'normal', 'multiply', 'screen', 'overlay', 'add', 'darken', 'lighten')
    plain = None
    if kind == 'solid':
        plain = n.color('color', '#FFFFFF')
    elif kind in ('linear', 'radial'):
        colors = n.colors('colors', 2, 8)
        plain = colors[0]
        stops = n.numbers('stops', None, len(colors), 0, 1)
        if stops and stops != sorted(stops):
            raise ThemeError(f'{n.path}.stops: числа должны идти по возрастанию')
        n.choice('scope', 'bubble', 'bubble', 'screen')
        if kind == 'linear':
            n.number('angle', 180, -360, 360)
        else:
            n.numbers('center', None, 2, -1, 2)
            n.number('radius', 1, .05, 4)
    elif kind == 'image':
        n.texture(n.need('file', 'png', 'webp', 'jpg', 'jpeg'))
        mode = n.choice('mode', 'tile', 'tile', 'stretch', 'cover', 'nineslice')
        n.number('scale', 1, .05, 8)
        n.bool('smooth', True)
        n.choice('scope', 'bubble', 'bubble', 'screen')
        if n.numbers('slice', None, 4, 0, 4096) is None and mode == 'nineslice':
            raise ThemeError(f'{n.path}: для nineslice нужно "slice": [слева, сверху, справа, снизу] в пикселях картинки')
    else:
        n.need('file', 'agsl')
        n.texture(n.file('texture', 'png', 'webp', 'jpg', 'jpeg'))
        if not n.has('fallback'):
            raise ThemeError(f'{n.path}: нужен цвет "fallback" для Android до 13, где шейдеров в пузырях нет')
        plain = n.color('fallback', None)
    n.done()
    return kind, plain


def check_fills(n, key):
    if not n.has(key):
        return []
    v = n.obj[key]
    if isinstance(v, dict):
        return [check_fill(n.child(key))]
    if not isinstance(v, list):
        return [('solid', n.color(key, None))]
    n.seen.add(key)
    if len(v) > 6:
        raise ThemeError(f'{n.at(key)}: не больше 6 слоёв')
    result = []
    for i, o in enumerate(v):
        where = f'{n.at(key)}[{i}]'
        result.append(check_fill(Node(o, where, n.files, n.warnings)) if isinstance(o, dict) else ('solid', color(where, o)))
    return result


def check_path(n):
    box = n.numbers('box', None, 2, 8, 400)
    if box is None:
        raise ThemeError(f'{n.path}: нужно "box": [ширина, высота]')
    n.numbers('split', None, 2, 0, 400)
    d = n.text('d', '', 8000)
    n.done()
    where = n.path + '.d'
    tokens = re.findall(r'[A-Za-z]|[-+]?[0-9.]+|[^\s,]', d)
    steps, letter, i = 0, None, 0
    while i < len(tokens):
        t = tokens[i]
        if t.isalpha():
            if t not in 'MLHVCQZz':
                raise ThemeError(f'{where}: команда «{t}» не поддерживается. Есть M L H V C Q Z, только заглавные (абсолютные координаты)')
            if steps == 0 and t != 'M':
                raise ThemeError(f'{where}: контур начинается с M')
            i += 1
            if t in 'Zz':
                steps, letter = steps + 1, None
                continue
            letter = t
        elif letter is None:
            raise ThemeError(f'{where}: вместо «{t}» ждали букву команды')
        for _ in range({'C': 6, 'Q': 4, 'H': 1, 'V': 1}.get(letter, 2)):
            try:
                v = float(tokens[i])
            except (IndexError, ValueError):
                raise ThemeError(f'{where}: после «{letter}» не хватает чисел')
            if not -20 <= v <= 420:
                raise ThemeError(f'{where}: число {v:g} вне контура')
            i += 1
        steps += 1
        letter = 'L' if letter == 'M' else letter
        if steps > 400:
            raise ThemeError(f'{where}: слишком много точек (больше 400)')
    if steps < 3:
        raise ThemeError(f'{where}: контур пустой')


def check_bubble(n):
    fills = check_fills(n, 'fill')
    if not fills:
        raise ThemeError(f'{n.path}: нужна заливка "fill"')
    shape = n.choice('shape', 'round', 'round', 'squircle', 'cut', 'notch', 'pixel', 'path')
    n.numbers('radius', None, 4, 0, 40)
    n.number('nearRadius', 6, 0, 40)
    n.number('pixel', 3, 1, 10)
    tail = n.choice('tail', 'telegram' if shape == 'round' else 'none', 'telegram', 'none', 'triangle', 'dots')
    if tail == 'telegram' and shape != 'round':
        raise ThemeError(f'{n.path}.tail: "telegram" бывает только у shape "round"; возьмите "triangle", "dots" или "none"')
    if tail == 'telegram' and isinstance(n.obj.get('radius'), list):
        n.warnings.append(f'{n.path}.radius: с хвостиком "telegram" все углы берутся по первому числу')
    if shape == 'path':
        p = n.child('path')
        if p is None:
            raise ThemeError(f'{n.path}: для shape "path" нужно поле "path"')
        check_path(p)
    w = n.child('wobble')
    if w:
        w.choice('form', 'sine', 'sine', 'zigzag', 'sketch')
        w.number('amplitude', 2, 0, 6)
        w.number('length', 40, 6, 400)
        w.integer('seed', 1, 0, 1000000)
        w.done()
    s = n.child('stroke')
    if s:
        fill = check_fills(s, 'fill')
        s.color('color', None) if not fill else None
        if fill and (len(fill) != 1 or fill[0][0] in ('image', 'shader')):
            raise ThemeError(f'{s.path}.fill: у обводки один цвет или один градиент')
        s.number('width', 1, .25, 8)
        s.numbers('dash', None, 2, .5, 100)
        s.number('glow', 0, 0, 24)
        s.color('glowColor', None)
        s.done()
    d = n.child('shadow')
    if d:
        d.color('color', None)
        d.number('blur', 4, .1, 24)
        d.number('dx', 0, -12, 12)
        d.number('dy', 1, -12, 12)
        d.done()
    n.color('selected', None)
    n.done()
    return fills


def check_background(n):
    kind = n.choice('type', None, 'color', 'gradient', 'mesh', 'image', 'video', 'shader')
    n.number('dim', 0, 0, .95)
    n.bool('parallax', False)
    clips = 0
    if kind == 'color':
        n.color('color', None)
    elif kind == 'gradient':
        n.colors('colors', 2, 8)
        n.number('angle', 180, -360, 360)
    elif kind == 'mesh':
        n.colors('colors', 3, 4)
    elif kind == 'image':
        n.need('file', *IMAGES)
        n.number('blur', 0, 0, 25)
    elif kind == 'video':
        n.need('file', 'mp4', 'webm')
        n.file('poster', *IMAGES)
        n.number('speed', 1, .25, 2)
        n.choice('order', 'sequence', 'sequence', 'shuffle')
        for c in n.children('clips', 64):
            start, end = c.number('start', 0, 0, 36000), c.number('end', -1, -1, 36000)
            if 0 <= end < start + 1:
                raise ThemeError(f'{c.path}: отрывок короче секунды')
            c.number('dim', -1, -1, .95)
            c.done()
            clips += 1
    else:
        n.need('file', 'glsl')
        n.file('poster', *IMAGES)
        n.integer('fps', 30, 5, 60)
        n.number('scale', .5, .1, 1)
        n.number('posterTime', 3, 0, 3600)
        n.file_list('channels', 4, *IMAGES)
    n.done()
    return kind, clips


def check_manifest(text, files, warnings):
    """files: {имя: использован ли}. Возвращает разобранный theme.json."""
    def constant(name):
        raise ValueError(name)

    try:
        root = json.loads(text, parse_constant=constant)
    except ValueError as e:
        raise ThemeError(f'theme.json не читается как JSON: {e}')
    if not isinstance(root, dict):
        raise ThemeError('theme.json: нужен объект { … }')
    n = Node(root, '', files, warnings)
    version = n.integer('format', -1, -1, 2 ** 31 - 1)
    if version < 1:
        raise ThemeError('В theme.json нет поля "format": 1')
    if version > FORMAT:
        raise ThemeError(f'Скрипт знает только format {FORMAT}')
    if not n.text('name', '', 60):
        raise ThemeError('В theme.json нет поля "name" (название темы)')
    theme_id = n.text('id', '', 60)
    if theme_id and not re.fullmatch(r'[a-z0-9_-]+', theme_id):
        raise ThemeError('id: можно строчные латинские буквы, цифры, _ и -')
    if not theme_id:
        warnings.append('id: без него новая версия темы встанет рядом со старой, а не вместо неё')
    n.text('author', '', 60)
    n.text('description', '', 400)
    base = n.choice('base', 'app', 'app', 'light', 'dark')
    n.file('attheme', 'attheme')
    own = {}
    colors = n.child('colors')
    if colors:
        for key in colors.obj:
            if key != 'comment':
                own[key] = colors.color(key, None)
    known = known_colors()
    for key in own:
        if key.startswith(NOT_CHAT):
            warnings.append(f'colors.{key}: действует, только если тема включена для всего Telegram, а не для одного чата')
        elif known and key not in known:
            near = [k for k in known if k.lower() == key.lower()]
            warnings.append(f'colors.{key}: такого цвета в Telegram нет' + (f', есть {near[0]}' if near else ''))

    if isinstance(root.get('app'), bool):
        n.bool('app', True)
    else:
        app = n.child('app')
        if app:
            for key in ('background', 'surface', 'text', 'accent'):
                app.color(key, None)
            app.done()

    clips = 0
    b = n.child('background')
    if b:
        _, clips = check_background(b)

    b = n.child('bubbles')
    looks = []
    if b:
        sides = {side: b.raw(side) for side in ('in', 'out')}
        b.integer('fps', 0, 0, 30)
        change = b.child('switch')
        on_clip, every = False, 0
        if change:
            on_clip, every = change.bool('clip', False), change.number('every', 0, 0, 3600)
            if 0 < every < 2:
                raise ThemeError('bubbles.switch.every: не чаще раза в 2 секунды')
            change.done()
        variants = b.children('variants', 12)
        for v in variants or [None]:
            look = {}
            for side in ('in', 'out'):
                o = sides[side]
                where = f'bubbles.{side}'
                if v is not None:
                    mine = v.raw(side)
                    where = f'{v.path}.{side}'
                    o = {**(o or {}), **(mine or {})} if o is not None or mine is not None else None
                if o is not None:
                    look[side] = check_bubble(Node(o, where, files, warnings))
            if v is not None:
                v.done()
            looks.append(look)
        b.done()
        if len(looks) > 1 and not on_clip and not every:
            warnings.append('bubbles.variants: без bubbles.switch виден только первый вариант')
        if on_clip and not clips:
            warnings.append('bubbles.switch.clip: у фона нет отрывков (background.clips)')

    f = n.child('fonts')
    if f:
        f.file('text', 'ttf', 'otf')
        f.file('bold', 'ttf', 'otf')
        f.number('scale', 1, .7, 1.5)
        f.number('letterSpacing', 0, -.05, .3)
        f.done()
    icons = n.child('icons')
    if icons:
        for key in icons.obj:
            if key == 'comment':
                continue
            if key not in ICONS:
                raise ThemeError(f'icons: нет иконки «{key}». Есть: {", ".join(ICONS)}')
            if isinstance(icons.obj[key], dict):
                one = icons.child(key)
                name = one.file('file', 'png', 'webp')
                one.bool('tint', True)
                one.done()
            else:
                name = icons.file(key, 'png', 'webp')
            if name is None:
                raise ThemeError(f'icons.{key}: нужен файл png или webp')
            icons.texture(name)
    s = n.child('spacing')
    if s:
        s.number('message', 0, 0, 24)
        s.number('near', 0, 0, 16)
        s.done()
    n.done()
    check_reading(looks, own, known, base, warnings)
    return root


def check_reading(looks, own, known, base, warnings):
    """Текст должен читаться на каждом пузыре: самая частая ошибка."""
    column = 1 if base == 'dark' else 0
    for side, text_key in (('in', 'chat_messageTextIn'), ('out', 'chat_messageTextOut')):
        text = own.get(text_key)
        if text is None:
            if any(side in look for look in looks) and base == 'app':
                warnings.append(f'colors.{text_key} не задан, а base "app": цвет текста возьмётся из темы пользователя и может слиться с пузырём')
                continue
            text = known.get(text_key, [None, None])[column] if known else None
        if text is None:
            continue
        for i, look in enumerate(looks):
            for kind, plain in look.get(side, [])[:1]:
                if plain and alpha(plain) > 150 and contrast(text, plain) < 4:
                    warnings.append(f'пузырь {side}, вариант {i + 1}: текст {text} на {plain} читается плохо (контраст {contrast(text, plain):.1f}, нужно от 4.5)')


def known_colors():
    path = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'colors.json')
    try:
        with open(path, encoding='utf-8') as f:
            return json.load(f)
    except OSError:
        return {}


# ---- файлы ----------------------------------------------------------------------------------------

def read_theme(path):
    """{имя: содержимое} из папки или из готового .spidertheme"""
    files = {}
    if os.path.isdir(path):
        for folder, dirs, names in os.walk(path):
            dirs[:] = sorted(d for d in dirs if d not in IGNORED)
            for name in sorted(names):
                if name in IGNORED or name.endswith('.spidertheme'):
                    continue
                full = os.path.join(folder, name)
                with open(full, 'rb') as f:
                    files[os.path.relpath(full, path).replace(os.sep, '/')] = f.read()
        return files
    if os.path.getsize(path) > MAX_ZIP:
        raise ThemeError(f'Файл темы больше {MAX_ZIP // MB} МБ')
    try:
        with zipfile.ZipFile(path) as z:
            for info in z.infolist():
                if not info.is_dir():
                    if info.file_size > MAX_UNPACKED:
                        raise ThemeError(f'«{info.filename}» слишком большой')
                    files[info.filename] = z.read(info)
    except zipfile.BadZipFile:
        raise ThemeError('Это не zip-архив с темой')
    return files


def check_files(files):
    if len(files) > MAX_FILES:
        raise ThemeError(f'В теме больше {MAX_FILES} файлов')
    for name, data in files.items():
        if len(name) > 120 or not re.fullmatch(r'[A-Za-z0-9_][A-Za-z0-9_./-]*', name) or '..' in name or '//' in name:
            raise ThemeError(f'Недопустимое имя файла: «{name}». Можно латинские буквы, цифры, _ - . и /')
        if ext(name) not in LIMITS:
            raise ThemeError(f'Файлы такого типа в теме не нужны: «{name}»')
        if len(data) > LIMITS[ext(name)]:
            raise ThemeError(f'«{name}»: {len(data) / MB:.1f} МБ, а можно до {LIMITS[ext(name)] / MB:g} МБ')
        check_signature(name, data)
    total = sum(map(len, files.values()))
    if total > MAX_UNPACKED:
        raise ThemeError(f'Распакованная тема больше {MAX_UNPACKED // MB} МБ')
    if 'theme.json' not in files:
        raise ThemeError('Нет theme.json (он должен лежать в корне, а не в папке)')


def check_signature(name, data):
    kind = ext(name)
    good = {'png': data[:8] == b'\x89PNG\r\n\x1a\n', 'jpg': data[:2] == b'\xff\xd8', 'jpeg': data[:2] == b'\xff\xd8',
            'webp': data[:4] == b'RIFF' and data[8:12] == b'WEBP', 'mp4': data[4:8] == b'ftyp', 'webm': data[:4] == b'\x1aE\xdf\xa3',
            'ttf': data[:4] in (b'\0\1\0\0', b'true'), 'otf': data[:4] == b'OTTO'}.get(kind, True)
    if not good:
        raise ThemeError(f'«{name}»: содержимое не похоже на {kind}')
    if kind == 'png':
        w, h = struct.unpack('>II', data[16:24])
        if max(w, h) > 8192:
            raise ThemeError(f'«{name}»: {w}×{h} пикселей, слишком много')


def image_size(data):
    """(ширина, высота) png, jpeg или webp; None, если не разобрать"""
    if data[:4] == b'\x89PNG':
        return struct.unpack('>II', data[16:24])
    if data[:2] == b'\xff\xd8':
        i = 2
        while i + 9 < len(data) and data[i] == 0xFF:
            mark, size = data[i + 1], struct.unpack('>H', data[i + 2:i + 4])[0]
            if 0xC0 <= mark <= 0xCF and mark not in (0xC4, 0xC8, 0xCC):
                h, w = struct.unpack('>HH', data[i + 5:i + 9])
                return w, h
            i += 2 + size
        return None
    if data[8:12] == b'WEBP':
        kind = data[12:16]
        if kind == b'VP8X':
            return int.from_bytes(data[24:27], 'little') + 1, int.from_bytes(data[27:30], 'little') + 1
        if kind == b'VP8L':
            bits = int.from_bytes(data[21:25], 'little')
            return (bits & 0x3FFF) + 1, (bits >> 14 & 0x3FFF) + 1
        if kind == b'VP8 ':
            w, h = struct.unpack('<HH', data[26:30])
            return w & 0x3FFF, h & 0x3FFF
    return None


def check_textures(files, used):
    pixels = 0
    for name, how in used.items():
        size = image_size(files[name]) if how == 'texture' else None
        if not size:
            continue
        if max(size) > TEXTURE_SIDE:
            raise ThemeError(f'«{name}»: {size[0]}×{size[1]}, а картинки пузырей и иконки бывают до {TEXTURE_SIDE} пикселей по большей стороне')
        pixels += size[0] * size[1]
    if pixels > TEXTURE_PIXELS:
        raise ThemeError(f'Картинки пузырей и иконки вместе больше {TEXTURE_PIXELS // 1_000_000} млн пикселей')


def check_shaders(files, warnings):
    tool = shutil.which('glslangValidator') or shutil.which('glslang')
    for name, data in files.items():
        if ext(name) not in ('glsl', 'agsl'):
            continue
        code = data.decode('utf-8')
        bare = re.sub(r'//[^\n]*|/\*.*?\*/', '', code, flags=re.S)
        if bare.count('{') != bare.count('}') or bare.count('(') != bare.count(')'):
            raise ThemeError(f'«{name}»: не сходятся скобки')
        if ext(name) == 'agsl':
            if not re.search(r'\b(half4|vec4|float4)\s+main\s*\(\s*(float2|vec2)\s+\w+\s*\)', bare):
                raise ThemeError(f'«{name}»: нужна функция half4 main(float2 p)')
            continue
        if not re.search(r'\bvoid\s+mainImage\s*\(', bare):
            raise ThemeError(f'«{name}»: нужна функция void mainImage(out vec4 fragColor, in vec2 fragCoord)')
        if re.search(r'\bvoid\s+main\s*\(|#\s*version|\buniform\b', bare):
            raise ThemeError(f'«{name}»: не нужны void main(), #version и свои uniform, их добавляет приложение')
        if re.search(r'[^\w.]\d+\s*[*/+-]\s*\d*\.\d|\d\.\d*\s*[*/+-]\s*\d+(?![\d.])', bare):
            warnings.append(f'«{name}»: похоже, целое число рядом с дробным (2*1.5). В GLSL ES нужно 2.0*1.5')
        if tool:
            compile_glsl(tool, name, code)
        else:
            warnings.append(f'«{name}»: не собран, нет glslangValidator. Проверьте на shadertoy.com или его собирает телефон при импорте')


GLSL_HEAD = '''#version 300 es
precision highp float; precision highp int; precision highp sampler2D;
uniform vec3 iResolution; uniform float iTime; uniform float iTimeDelta; uniform float iFrameRate; uniform int iFrame;
uniform vec4 iMouse; uniform vec4 iDate; uniform vec3 iChannelResolution[4];
uniform sampler2D iChannel0; uniform sampler2D iChannel1; uniform sampler2D iChannel2; uniform sampler2D iChannel3;
uniform float iScroll; uniform vec2 iMessage; uniform float iDim;
out vec4 spider_out;
#line 1
'''
GLSL_TAIL = '\nvoid main() { vec4 c = vec4(0.0); mainImage(c, gl_FragCoord.xy); spider_out = vec4(c.rgb * (1.0 - iDim), 1.0); }\n'


def compile_glsl(tool, name, code):
    with tempfile.TemporaryDirectory() as folder:
        path = os.path.join(folder, 'theme.frag')
        with open(path, 'w', encoding='utf-8') as f:
            f.write(GLSL_HEAD + code + GLSL_TAIL)
        run = subprocess.run([tool, path], capture_output=True, text=True)
        if run.returncode:
            raise ThemeError(f'«{name}» не собрался:\n' + run.stdout.replace(path, name).strip())


def check(path):
    warnings = []
    files = read_theme(path)
    check_files(files)
    used = {name: name == 'theme.json' for name in files}
    root = check_manifest(files['theme.json'].decode('utf-8-sig'), used, warnings)
    check_textures(files, used)
    check_shaders(files, warnings)
    for name, was in used.items():
        if not was and ext(name) not in ('txt', 'md'):
            warnings.append(f'файл «{name}» в theme.json не упомянут')
    return root, files, warnings


def main():
    for stream in (sys.stdout, sys.stderr):
        if isinstance(stream, io.TextIOWrapper):
            stream.reconfigure(encoding='utf-8', errors='replace')
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('command', choices=['check', 'pack'])
    parser.add_argument('theme', help='папка с theme.json или готовый .spidertheme')
    parser.add_argument('-o', '--out', help='куда сохранить (для pack)')
    args = parser.parse_args()
    try:
        root, files, warnings = check(args.theme)
        for w in warnings:
            print('ЗАМЕЧАНИЕ:', w)
        if args.command == 'pack':
            out = args.out or os.path.normpath(args.theme) + '.spidertheme'
            with zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as z:
                for name in sorted(files, key=lambda x: (x != 'theme.json', x)):
                    packed = zipfile.ZIP_STORED if ext(name) in ('mp4', 'webm', 'jpg', 'jpeg', 'png', 'webp') else zipfile.ZIP_DEFLATED
                    info = zipfile.ZipInfo(name, (2026, 1, 1, 0, 0, 0))  # одинаковая тема - одинаковый файл
                    z.writestr(info, files[name], packed)
            if os.path.getsize(out) > MAX_ZIP:
                raise ThemeError(f'Файл темы больше {MAX_ZIP // MB} МБ')
            print(f'Готово: {out} ({os.path.getsize(out) / MB:.2f} МБ)')
        else:
            print(f'Тема «{root["name"]}» годится')
        return 0
    except ThemeError as e:
        print('ОШИБКА:', e)
        return 1
    except (OSError, UnicodeDecodeError) as e:
        print('ОШИБКА:', e)
        return 1


if __name__ == '__main__':
    sys.exit(main())
