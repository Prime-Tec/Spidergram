# The native libraries of the last release: their sources have not changed, and building them takes long.
import io, json, os, urllib.request, zipfile
u = json.load(urllib.request.urlopen("https://github.com/Prime-Tec/Spidergram/releases/latest/download/update.json"))
print("libraries from", u["file_url"])
z = zipfile.ZipFile(io.BytesIO(urllib.request.urlopen(u["file_url"]).read()))
d = "TMessagesProj/e2e_libs/arm64-v8a"
os.makedirs(d, exist_ok=True)
for n in z.namelist():
    if n in ("lib/arm64-v8a/libtmessages.49.so", "lib/arm64-v8a/libtwidget.so"):  # the others come with the dependencies
        open(os.path.join(d, os.path.basename(n)), "wb").write(z.read(n))
        print("  ", os.path.basename(n), z.getinfo(n).file_size)
