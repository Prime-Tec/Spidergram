/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which devices of a chat this device trusts. Pure Java (testable on a desktop JVM).
 *
 * Trust starts at this device and spreads only through signed decisions (VOUCH): a device is
 * trusted when a trusted device approved exactly its public keys. A rejected device is out for
 * good, and so is everything that was trusted only because of it (an attacker's device cannot
 * leave helpers behind).
 *
 * Rejections are weighed by seniority: the earlier a device was approved (the latest approval time
 * on its best path from this device), the earlier its rejections are applied, and a rejection by a
 * device that is already out does not count. So a stranger who got approved by mistake cannot
 * throw out the members who were there before him: their veto is applied first. Nobody can make
 * themselves older, because the time on a path is that of its latest approval, signed by someone
 * else. The result depends only on the set of decisions, never on the order they arrived in.
 *
 * Group keys are given only to trusted devices and accepted only from them.
 */
final class SpiderTrust {

    private SpiderTrust() {
    }

    static final class Result {
        /** Device keys ("userId:deviceId"), this device included. */
        final Set<String> trusted;
        final Set<String> rejected;
        /** Who approved each trusted device (the first approval on its path), for display. */
        final Map<String, String> approvedBy;

        Result(Set<String> trusted, Set<String> rejected, Map<String, String> approvedBy) {
            this.trusted = Collections.unmodifiableSet(trusted);
            this.rejected = Collections.unmodifiableSet(rejected);
            this.approvedBy = Collections.unmodifiableMap(approvedBy);
        }

        boolean isTrusted(String deviceKey) {
            return trusted.contains(deviceKey);
        }

        boolean isRejected(String deviceKey) {
            return rejected.contains(deviceKey);
        }

        /** True if the owner of this device already has another trusted device. */
        boolean ownerHasOtherTrusted(String deviceKey) {
            long owner = userOf(deviceKey);
            for (String k : trusted) {
                if (!k.equals(deviceKey) && userOf(k) == owner) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * @param self    this device's key
     * @param pinned  known public keys of devices (trust on first use), by device key
     * @param vouches every decision seen in the chat, signatures already verified
     */
    static Result compute(String self, Map<String, SpiderControl.Bundle> pinned, Collection<SpiderControl.Vouch> vouches) {
        return compute(self, pinned, vouches, false, null, null);
    }

    static Result compute(String self, Map<String, SpiderControl.Bundle> pinned, Collection<SpiderControl.Vouch> vouches,
                          boolean autoTrust, Collection<String> chatMembers) {
        return compute(self, pinned, vouches, autoTrust, chatMembers, null);
    }

    static Result compute(String self, Map<String, SpiderControl.Bundle> pinned, Collection<SpiderControl.Vouch> vouches,
                          boolean autoTrust, Collection<String> chatMembers, Map<String, Long> firstSeen) {
        return compute(self, pinned, vouches, autoTrust, chatMembers, firstSeen, null);
    }

    static Result compute(String self, Map<String, SpiderControl.Bundle> pinned, Collection<SpiderControl.Vouch> vouches,
                          boolean autoTrust, Collection<String> chatMembers, Map<String, Long> firstSeen,
                          Collection<String> localTrust) {
        return compute(self, pinned, vouches, autoTrust, chatMembers, firstSeen, localTrust, null, null);
    }

    /**
     * @param autoTrust     true for private chats (TOFU: pinned chat members are trusted unless rejected);
     *                      false for groups (requires signed VOUCH approvals).
     * @param chatMembers   device keys belonging to this chat (used when {@code autoTrust} is true)
     * @param firstSeen     earliest message timestamp (Unix seconds) at which each device appeared in this chat
     * @param localTrust    optional local trust roots (e.g. group admins whose key was auto-accepted on join)
     * @param localRejected optional locally rejected device keys (never broadcast to the group)
     * @param groupAdmins   optional set of current group admin userIds when cached (null if unknown or DM)
     */
    static Result compute(String self, Map<String, SpiderControl.Bundle> pinned, Collection<SpiderControl.Vouch> vouches,
                          boolean autoTrust, Collection<String> chatMembers, Map<String, Long> firstSeen,
                          Collection<String> localTrust, Collection<String> localRejected, Set<Long> groupAdmins) {
        Map<String, byte[]> hashes = new HashMap<>();
        List<SpiderControl.Vouch> approvals = new ArrayList<>();
        List<SpiderControl.Vouch> rejections = new ArrayList<>();
        for (SpiderControl.Vouch v : vouches) {
            SpiderControl.Bundle author = pinned.get(v.key());
            if (author == null || !SpiderCrypto.constantTimeEquals(author.ed25519, v.ed25519)) {
                continue; // signed by a key that is not the one we know for that device
            }
            if (v.key().equals(v.targetKey())) {
                continue; // nobody vouches for themselves
            }
            if (v.approves()) {
                SpiderControl.Bundle target = pinned.get(v.targetKey());
                if (target == null) {
                    continue; // keys not seen yet: counts once they are
                }
                byte[] h = hashes.get(v.targetKey());
                if (h == null) {
                    h = target.hash();
                    hashes.put(v.targetKey(), h);
                }
                if (Arrays.equals(h, v.targetHash)) {
                    approvals.add(v);
                }
            } else {
                rejections.add(v);
            }
        }
        // Deterministic order, so "approved by" is the same on every device.
        Collections.sort(approvals, (a, b) -> a.created != b.created ? Long.compare(a.created, b.created) : a.id().compareTo(b.id()));

        Set<String> seedRejected = new HashSet<>();
        if (localRejected != null) {
            for (String k : localRejected) {
                if (k != null && !k.equals(self)) {
                    seedRejected.add(k);
                }
            }
        }

        // Seniority: the earliest moment each device could have become trusted, where a path is
        // as late as its latest approval. This device is the oldest of all.
        final Map<String, Long> rank = new HashMap<>();
        rank.put(self, Long.MIN_VALUE);
        if (localTrust != null) {
            for (String k : localTrust) {
                if (k != null && !k.equals(self) && !seedRejected.contains(k) && pinned.containsKey(k)) {
                    rank.put(k, Long.MIN_VALUE + 1);
                }
            }
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (SpiderControl.Vouch a : approvals) {
                if (seedRejected.contains(a.key()) || seedRejected.contains(a.targetKey())) {
                    continue;
                }
                Long ra = rank.get(a.key());
                if (ra == null) {
                    continue;
                }
                long candidate = Math.max(ra, a.created);
                Long rt = rank.get(a.targetKey());
                if (rt == null || candidate < rt) {
                    rank.put(a.targetKey(), candidate);
                    changed = true;
                }
            }
        }
        final Set<String> explicit = new HashSet<>(rank.keySet());
        if (autoTrust && chatMembers != null) {
            long order = 0;
            for (String k : chatMembers) {
                if (pinned.containsKey(k) && !rank.containsKey(k)) {
                    Long seen = firstSeen == null ? null : firstSeen.get(k);
                    if (seen != null && seen > 0) {
                        rank.put(k, (1L << 60) + seen);
                    } else {
                        // Untimed device: strictly junior to any device with a known/migrated timestamp.
                        rank.put(k, (1L << 61) + order++);
                    }
                }
            }
        }

        List<SpiderControl.Vouch> applicable = new ArrayList<>();
        for (SpiderControl.Vouch v : rejections) {
            if (!rank.containsKey(v.key()) || v.targetKey().equals(self)) {
                continue;
            }
            if (autoTrust && !explicit.contains(v.key())) {
                // An auto-trusted (unverified) device in a private chat may only revoke a newer
                // device of its own account, never the other person or an older/verified device.
                if (userOf(v.key()) != userOf(v.targetKey()) || explicit.contains(v.targetKey())) {
                    continue;
                }
                Long rt = rank.get(v.targetKey());
                if (rt != null && rank.get(v.key()) >= rt) {
                    continue;
                }
            } else if (!autoTrust && !v.key().equals(self)) {
                // In groups, prevent a junior/non-admin device from revoking a senior member or an admin.
                Long ra = rank.get(v.key());
                Long rt = rank.get(v.targetKey());
                long authorUid = userOf(v.key());
                long targetUid = userOf(v.targetKey());
                if (groupAdmins != null) {
                    boolean authorAdmin = groupAdmins.contains(authorUid);
                    boolean targetAdmin = groupAdmins.contains(targetUid);
                    if (!authorAdmin) {
                        // Non-admin may only revoke a newer device of their own account.
                        if (authorUid != targetUid || (rt != null && ra >= rt)) {
                            continue;
                        }
                    } else if (targetAdmin && rt != null && ra >= rt) {
                        // A junior admin cannot revoke a senior admin.
                        continue;
                    }
                } else if (rt != null && ra >= rt) {
                    // Admin list unknown: fall back to strict seniority (never revoke an older/ancestor device).
                    continue;
                }
            }
            applicable.add(v);
        }
        Collections.sort(applicable, (a, b) -> {
            int c = Long.compare(rank.get(a.key()), rank.get(b.key()));
            if (c == 0) {
                c = a.key().compareTo(b.key());
            }
            return c != 0 ? c : a.id().compareTo(b.id());
        });
        Set<String> rejected = new HashSet<>(seedRejected);
        for (SpiderControl.Vouch v : applicable) {
            if (rejected.contains(v.key()) || rejected.contains(v.targetKey())) {
                continue;
            }
            if ((!autoTrust || explicit.contains(v.key())) && !closure(self, localTrust, pinned, approvals, rejected, null).contains(v.key())) {
                continue; // its author lost its trust to an earlier, more senior rejection
            }
            rejected.add(v.targetKey());
        }
        Map<String, String> by = new HashMap<>();
        Set<String> trusted = closure(self, localTrust, pinned, approvals, rejected, by);
        if (autoTrust && chatMembers != null) {
            for (String k : chatMembers) {
                if (pinned.containsKey(k) && !rejected.contains(k)) {
                    trusted.add(k);
                }
            }
        }
        return new Result(trusted, rejected, by);
    }

    private static Set<String> closure(String self, Collection<String> localTrust, Map<String, SpiderControl.Bundle> pinned,
                                       List<SpiderControl.Vouch> approvals, Set<String> excluded, Map<String, String> by) {
        Set<String> t = new LinkedHashSet<>();
        t.add(self);
        if (localTrust != null) {
            for (String k : localTrust) {
                if (k != null && !k.equals(self) && !excluded.contains(k) && pinned.containsKey(k)) {
                    t.add(k);
                }
            }
        }
        boolean changed = true;
        while (changed) {
            changed = false;
            for (SpiderControl.Vouch v : approvals) {
                String target = v.targetKey();
                if (t.contains(target) || excluded.contains(target) || !t.contains(v.key())) {
                    continue;
                }
                t.add(target);
                if (by != null) {
                    by.put(target, v.key());
                }
                changed = true;
            }
        }
        return t;
    }

    static long deviceOf(String deviceKey) {
        try {
            return Long.parseLong(deviceKey.substring(deviceKey.indexOf(':') + 1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static long userOf(String deviceKey) {
        int at = deviceKey.indexOf(':');
        try {
            return Long.parseLong(at < 0 ? deviceKey : deviceKey.substring(0, at));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
