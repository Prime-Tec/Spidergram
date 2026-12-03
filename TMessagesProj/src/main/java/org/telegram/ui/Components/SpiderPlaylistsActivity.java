package org.telegram.ui.Components;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.messenger.Utilities;
import org.telegram.messenger.spidergram.SpiderMusic;
import org.telegram.messenger.spidergram.SpiderPlaylistResolver;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;

/** A native screen for the library and another instance for one playlist. */
public final class SpiderPlaylistsActivity extends BaseFragment implements NotificationCenter.NotificationCenterDelegate {
    private static final int ADD = 1;
    private static final int OPTIONS = 2;
    private static final int CONTROLS = 2;
    private final String listId;
    private final SpiderMusic.Track adding;
    private ArrayList<SpiderMusic.Playlist> lists;
    private SpiderMusic.Playlist playlist;
    private RecyclerListView recycler;
    private LinearLayoutManager layout;
    private Rows rows;
    private boolean destroyed;
    private int generation;

    private final LinkedHashMap<Integer, SpiderPlaylistResolver.Result[]> pages = new LinkedHashMap<>(8, .75f, true);
    private final LinkedHashSet<Integer> pending = new LinkedHashSet<>();
    private final HashMap<Integer, SpiderPlaylistResolver> loading = new HashMap<>();

    private SpiderPlaylistResolver playRequest;
    private AlertDialog progress;
    private int playbackRun;
    private final Runnable nextPage = this::pumpVisible;

    private SpiderPlaylistsActivity(String listId, SpiderMusic.Track adding) {
        this.listId = listId;
        this.adding = adding;
    }

    public static SpiderPlaylistsActivity create(int account, SpiderMusic.Track adding) {
        SpiderPlaylistsActivity fragment = new SpiderPlaylistsActivity(null, adding);
        fragment.setCurrentAccount(account);
        return fragment;
    }

    @Override public boolean onFragmentCreate() {
        if (!super.onFragmentCreate()) return false;
        getNotificationCenter().addObserver(this, NotificationCenter.fileLoadFailed);
        getNotificationCenter().addObserver(this, NotificationCenter.messagesDeleted);
        getNotificationCenter().addObserver(this, NotificationCenter.removeAllMessagesFromDialog);
        return true;
    }

    @Override public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override public void onItemClick(int id) {
                if (id == -1) finishFragment();
                else if (id == ADD) createList();
                else if (id == OPTIONS) listOptions();
            }
        });
        if (listId == null) {
            actionBar.createMenu().addItem(ADD, R.drawable.msg_add)
                .setContentDescription(str(R.string.SpiderPlaylistNew));
        } else {
            actionBar.createMenu().addItem(OPTIONS, R.drawable.ic_ab_other)
                .setContentDescription(str(R.string.AccDescrMoreOptions));
        }

        FrameLayout root = new FrameLayout(context);
        root.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite));
        fragmentView = root;
        layout = new LinearLayoutManager(context);
        recycler = new RecyclerListView(context, getResourceProvider());
        recycler.setLayoutManager(layout);
        recycler.setVerticalScrollBarEnabled(false);
        rows = new Rows();
        recycler.setAdapter(rows);
        root.addView(recycler, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        TextView empty = new TextView(context);
        empty.setGravity(Gravity.CENTER);
        empty.setTextColor(getThemedColor(Theme.key_windowBackgroundWhiteGrayText));
        empty.setTextSize(16);
        empty.setText(str(R.string.SpiderPlaylistsEmpty));
        root.addView(empty, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        recycler.setEmptyView(empty);

        recycler.setOnItemClickListener((view, position) -> onRow(position));
        recycler.setOnItemLongClickListener((view, position) -> {
            if (playlist == null && listId == null && adding == null && position >= 0 && position < lists.size()) {
                openList(lists.get(position).id);
                return true;
            }
            int index = position - CONTROLS;
            if (playlist == null || index < 0 || index >= playlist.tracks.size()) return false;
            removeTrack(index);
            return true;
        });
        refresh();
        return fragmentView;
    }

    @Override public void onResume() {
        super.onResume();
        if (rows != null && (listId == null || changedElsewhere())) refresh();
    }

    private boolean changedElsewhere() {
        SpiderMusic.Playlist stored = SpiderMusic.find(SpiderMusic.read(currentAccount), listId);
        if (stored == null || playlist == null) return stored != playlist;
        return !stored.name.equals(playlist.name) || !stored.tracks.equals(playlist.tracks);
    }

    private static String str(int id) { return LocaleController.getString(id); }

    private void refresh() {
        lists = SpiderMusic.read(currentAccount);
        playlist = listId == null ? null : SpiderMusic.find(lists, listId);
        actionBar.setTitle(playlist == null ? str(adding == null ? R.string.SpiderPlaylists : R.string.SpiderPlaylistAdd) : playlist.name);
        resetPages();
    }

    private void resetPages() {
        generation++;
        if (recycler != null) recycler.removeCallbacks(nextPage);
        for (SpiderPlaylistResolver request : loading.values()) request.cancel();
        loading.clear();
        pending.clear();
        pages.clear();
        if (rows != null) rows.notifyDataSetChanged();
    }

    @Override public void onFragmentDestroy() {
        destroyed = true;
        getNotificationCenter().removeObserver(this, NotificationCenter.fileLoadFailed);
        getNotificationCenter().removeObserver(this, NotificationCenter.messagesDeleted);
        getNotificationCenter().removeObserver(this, NotificationCenter.removeAllMessagesFromDialog);
        for (SpiderPlaylistResolver request : loading.values()) request.cancel();
        loading.clear();
        if (recycler != null) recycler.removeCallbacks(nextPage);
        cancelPlay();
        super.onFragmentDestroy();
    }

    @Override public void didReceivedNotification(int id, int account, Object... args) {
        if (playlist == null || recycler == null || destroyed) return;
        if (id == NotificationCenter.fileLoadFailed && args.length != 0 && args[0] != null) {
            ArrayList<Integer> stalePages = new ArrayList<>();
            for (java.util.Map.Entry<Integer, SpiderPlaylistResolver.Result[]> page : pages.entrySet()) {
                for (SpiderPlaylistResolver.Result value : page.getValue()) {
                    if (value.state == SpiderPlaylistResolver.State.READY &&
                            args[0].equals(value.track.getFileName()) && SpiderMusic.relayUnavailable(value.track)) {
                        stalePages.add(page.getKey());
                        break;
                    }
                }
            }
            for (int start : stalePages) {
                SpiderPlaylistResolver.Result[] page = pages.remove(start);
                if (page != null) rows.notifyItemRangeChanged(start + CONTROLS, page.length);
            }
        } else if (id == NotificationCenter.messagesDeleted && args.length >= 3 && !Boolean.TRUE.equals(args[2])) {
            long channelId = (Long) args[1];
            List<?> deleted = (List<?>) args[0];
            for (SpiderMusic.Track ref : playlist.tracks) {
                if ((channelId == 0 || ref.dialogId == -channelId) &&
                        (deleted.contains(ref.messageId) || ref.isRelay())) {
                    cancelPlay();
                    resetPages();
                    break;
                }
            }
        } else if (id == NotificationCenter.removeAllMessagesFromDialog && args.length > 0) {
            long dialog = (Long) args[0];
            for (SpiderMusic.Track ref : playlist.tracks) {
                if (ref.dialogId == dialog) {
                    cancelPlay();
                    resetPages();
                    break;
                }
            }
        }
    }

    private void openList(String id) {
        SpiderPlaylistsActivity next = new SpiderPlaylistsActivity(id, null);
        next.setCurrentAccount(currentAccount);
        presentFragment(next);
    }

    private void createList() {
        if (getParentActivity() == null) return;
        SpiderMusicUi.askName(getParentActivity(), getResourceProvider(), "", name -> {
            SpiderMusic.Playlist created = new SpiderMusic.Playlist(name);
            if (adding != null) created.tracks.add(adding);
            SpiderMusic.edit(currentAccount, stored -> stored.add(created));
            if (adding != null) {
                toast(R.string.SpiderPlaylistAdded);
                finishFragment();
            } else {
                refresh();
                openList(created.id);
            }
        });
    }

    private void addTo(SpiderMusic.Playlist target) {
        final boolean[] added = {false};
        SpiderMusic.edit(currentAccount, stored -> {
            SpiderMusic.Playlist now = SpiderMusic.find(stored, target.id);
            added[0] = now != null && !now.tracks.contains(adding) && now.tracks.add(adding);
            return added[0];
        });
        toast(added[0] ? R.string.SpiderPlaylistAdded : R.string.SpiderPlaylistAlreadyAdded);
        finishFragment();
    }

    private void listOptions() {
        if (playlist == null || getParentActivity() == null) return;
        CharSequence[] choices = {str(R.string.SpiderPlaylistRename), str(R.string.SpiderPlaylistRetry),
            str(R.string.SpiderPlaylistDelete)};
        showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider()).setTitle(playlist.name)
            .setItems(choices, (dialog, index) -> {
                if (index == 0) {
                    final String id = listId;
                    SpiderMusicUi.askName(getParentActivity(), getResourceProvider(), playlist.name, name -> {
                        SpiderMusic.edit(currentAccount, stored -> {
                            SpiderMusic.Playlist now = SpiderMusic.find(stored, id);
                            if (now == null) return false;
                            now.name = name;
                            return true;
                        });
                        refresh();
                    });
                } else if (index == 1) {
                    resetPages();
                } else {
                    showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                        .setTitle(str(R.string.SpiderPlaylistDelete)).setMessage(playlist.name)
                        .setNegativeButton(str(R.string.Cancel), null)
                        .setPositiveButton(str(R.string.Delete), (d, w) -> {
                            SpiderMusic.edit(currentAccount, stored -> stored.remove(SpiderMusic.find(stored, listId)));
                            finishFragment();
                        }).create());
                }
            }).setNegativeButton(str(R.string.Cancel), null).create());
    }

    private void removeTrack(int index) {
        SpiderMusic.Track ref = playlist.tracks.get(index);
        showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider())
            .setTitle(str(R.string.SpiderPlaylistRemoveTrack))
            .setMessage(str(R.string.SpiderPlaylistRemoveOnly))
            .setPositiveButton(str(R.string.Delete), (d, w) -> {
                SpiderMusic.edit(currentAccount, stored -> {
                    SpiderMusic.Playlist now = SpiderMusic.find(stored, listId);
                    return now != null && now.tracks.remove(ref);
                });
                refresh();
            }).setNegativeButton(str(R.string.Cancel), null).create());
    }

    private void toast(int id) {
        if (getParentActivity() != null) Toast.makeText(getParentActivity(), str(id), Toast.LENGTH_SHORT).show();
    }

    private void onRow(int position) {
        if (listId == null) {
            if (position < 0 || position >= lists.size()) return;
            if (adding != null) addTo(lists.get(position)); else openList(lists.get(position).id);
            return;
        }
        if (playlist == null) return;
        if (position < CONTROLS) {
            play(position == 1 ? -2 : -1);
            return;
        }
        int index = position - CONTROLS;
        if (index < 0 || index >= playlist.tracks.size()) return;
        SpiderPlaylistResolver.Result result = rowResult(index);
        if (result == null || result.state == SpiderPlaylistResolver.State.RETRYABLE) {
            int start = pageStart(index);
            pages.remove(start);
            requestVisible(start);
        } else if (result.state == SpiderPlaylistResolver.State.READY) {
            play(index);
        } else {
            toast(R.string.SpiderTrackUnavailable);
        }
    }

    private static int pageStart(int index) { return index - index % SpiderPlaylistResolver.PAGE_SIZE; }

    private SpiderPlaylistResolver.Result rowResult(int index) {
        int start = pageStart(index);
        SpiderPlaylistResolver.Result[] page = pages.get(start);
        return page == null ? null : page[index - start];
    }

    private void requestVisible(int start) {
        if (destroyed || pages.containsKey(start) || loading.containsKey(start)) return;
        if (pending.add(start)) {
            recycler.removeCallbacks(nextPage);
            recycler.post(nextPage);
        }
    }

    private void pumpVisible() {
        if (destroyed || playlist == null || recycler == null || progress != null) return;
        while (loading.size() < 2 && !pending.isEmpty()) {
            int start = pending.iterator().next();
            pending.remove(start);
            int end = Math.min(playlist.tracks.size(), start + SpiderPlaylistResolver.PAGE_SIZE);
            int first = layout.findFirstVisibleItemPosition() - CONTROLS;
            int last = layout.findLastVisibleItemPosition() - CONTROLS;
            if (start >= end || (last >= 0 && (end < first - SpiderPlaylistResolver.PAGE_SIZE ||
                    start > last + SpiderPlaylistResolver.PAGE_SIZE))) continue;
            final int epoch = generation;
            SpiderPlaylistResolver request = SpiderPlaylistResolver.start(currentAccount, playlist.tracks.subList(start, end), result -> {
                if (destroyed || generation != epoch) return;
                loading.remove(start);
                cachePeerMetadata(start, result);
                pages.put(start, result);
                if (pages.size() > 8) pages.remove(pages.keySet().iterator().next());
                rows.notifyItemRangeChanged(start + CONTROLS, result.length);
                pumpVisible();
            });
            loading.put(start, request);
        }
    }

    /** Upgrade v1 entries from the real peer while its message is still available. */
    private void cachePeerMetadata(int start, SpiderPlaylistResolver.Result[] page) {
        ArrayList<SpiderMusic.Track> upgraded = new ArrayList<>();
        for (int i = 0; i < page.length; i++) {
            SpiderMusic.Track previous = playlist.tracks.get(start + i);
            if (!previous.lacksPeerMetadata() || page[i].state != SpiderPlaylistResolver.State.READY) continue;
            SpiderMusic.Track current = SpiderMusic.capture(page[i].track);
            if (current != null && previous.equals(current) && !current.lacksPeerMetadata()) {
                playlist.tracks.set(start + i, current);
                upgraded.add(current);
            }
        }
        if (upgraded.isEmpty()) return;
        SpiderMusic.edit(currentAccount, stored -> {
            SpiderMusic.Playlist now = SpiderMusic.find(stored, listId);
            if (now == null) return false;
            for (SpiderMusic.Track track : upgraded) {
                int at = now.tracks.indexOf(track);
                if (at >= 0) now.tracks.set(at, track);
            }
            return true;
        });
    }

    private void cancelPlay() {
        playbackRun++;
        if (playRequest != null) {
            playRequest.cancel();
            playRequest = null;
        }
        if (progress != null) {
            progress.dismiss();
            progress = null;
        }
    }

    private void play(int requestedTrack) {
        if (progress != null || playlist == null || playlist.tracks.isEmpty() || getParentActivity() == null) return;
        for (SpiderPlaylistResolver request : loading.values()) request.cancel();
        loading.clear();
        ArrayList<SpiderMusic.Track> refs = new ArrayList<>(playlist.tracks);
        ArrayList<MessageObject> queue = new ArrayList<>();
        MessageObject[] requested = {null};
        // Playing an entire list is an explicit action; unlike scrolling it resolves all pages.
        progress = new AlertDialog(getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.setCanCancel(true);
        progress.setOnCancelListener(d -> { cancelPlay(); pumpVisible(); });
        progress.showDelayed(200);
        resolveForPlay(refs, 0, queue, requestedTrack, requested, ++playbackRun);
    }

    private void resolveForPlay(List<SpiderMusic.Track> refs, int start, ArrayList<MessageObject> queue,
                                int requestedTrack, MessageObject[] requested, int run) {
        if (destroyed || run != playbackRun) return;
        if (start >= refs.size()) {
            cancelPlay();
            MessageObject current = requested[0];
            if (requestedTrack < 0) {
                ArrayList<MessageObject> eligible = new ArrayList<>();
                for (MessageObject track : queue) if (!SpiderMusic.isMuted(track)) eligible.add(track);
                if (!eligible.isEmpty()) current = eligible.get(requestedTrack == -2 ? Utilities.random.nextInt(eligible.size()) : 0);
            }
            if (current == null) {
                toast(requestedTrack < 0 ? R.string.SpiderPlaylistNoTracks : R.string.SpiderTrackUnavailable);
            } else {
                MediaController controller = MediaController.getInstance();
                if (requestedTrack < 0) controller.setPlaybackOrderType(requestedTrack == -2 ? 2 : 0);
                if (controller.setSpiderPersonalPlaylist(queue, current) && getParentActivity() instanceof LaunchActivity) {
                    showDialog(new AudioPlayerAlert(getParentActivity(), getResourceProvider()));
                }
            }
            pumpVisible();
            return;
        }
        int end = Math.min(refs.size(), start + SpiderPlaylistResolver.PAGE_SIZE);
        SpiderPlaylistResolver.Result[] existing = pages.get(start);
        if (existing != null && existing.length == end - start) {
            appendPage(existing, start, queue, requestedTrack, requested);
            recycler.post(() -> resolveForPlay(refs, end, queue, requestedTrack, requested, run));
            return;
        }
        playRequest = SpiderPlaylistResolver.start(currentAccount, refs.subList(start, end), result -> {
            if (destroyed || run != playbackRun) return;
            playRequest = null;
            appendPage(result, start, queue, requestedTrack, requested);
            resolveForPlay(refs, end, queue, requestedTrack, requested, run);
        });
    }

    private void appendPage(SpiderPlaylistResolver.Result[] page, int start, ArrayList<MessageObject> queue,
                            int requestedTrack, MessageObject[] requested) {
        for (int i = 0; i < page.length; i++) {
            SpiderPlaylistResolver.Result result = page[i];
            if (result.state != SpiderPlaylistResolver.State.READY || SpiderMusic.relayUnavailable(result.track)) continue;
            queue.add(result.track);
            if (start + i == requestedTrack) requested[0] = result.track;
        }
    }

    private final class Rows extends RecyclerListView.SelectionAdapter {
        @Override public boolean isEnabled(RecyclerView.ViewHolder holder) { return true; }

        @Override public int getItemCount() {
            if (listId == null) return lists == null ? 0 : lists.size();
            return playlist == null ? 0 : CONTROLS + playlist.tracks.size();
        }

        @Override public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            return new RecyclerListView.Holder(new TextSettingsCell(parent.getContext(), getResourceProvider()));
        }

        @Override public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            TextSettingsCell cell = (TextSettingsCell) holder.itemView;
            boolean divider = position + 1 < getItemCount();
            if (listId == null) {
                SpiderMusic.Playlist item = lists.get(position);
                cell.setTextAndValue(item.name, String.valueOf(item.tracks.size()), divider);
            } else if (position < CONTROLS) {
                cell.setText(str(position == 0 ? R.string.SpiderPlaylistPlay : R.string.SpiderPlaylistShuffle), divider);
            } else {
                int index = position - CONTROLS;
                SpiderPlaylistResolver.Result result = rowResult(index);
                if (result == null) {
                    cell.setText(str(R.string.SpiderPlaylistLoadingTrack), divider);
                    requestVisible(pageStart(index));
                } else if (result.state == SpiderPlaylistResolver.State.READY) {
                    cell.setTextAndValue(result.track.getMusicTitle(), result.track.getMusicAuthor(), divider);
                } else {
                    String status = str(result.state == SpiderPlaylistResolver.State.RETRYABLE ?
                        R.string.SpiderPlaylistTapRetry : R.string.SpiderTrackUnavailable);
                    if (result.track != null) cell.setTextAndValue(result.track.getMusicTitle(), status, divider);
                    else cell.setText(status, divider);
                }
            }
        }
    }
}
