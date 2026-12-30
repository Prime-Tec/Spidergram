/*
 * Spidergram: end-to-end encryption for chosen Telegram group chats.
 * Licensed under GNU GPL v. 2 or later, like the rest of this source tree.
 */

package org.telegram.messenger.spidergram;

import org.telegram.messenger.BuildConfig;

/**
 * Test branch only: the build for the test bench (SPIDER_TESTLAB=1 when it is built). It knows Telegram's test
 * servers and the mailbox server of the bench, and has no notifications, updates or "circle" bot.
 *
 * {@link #ON} is a constant for the compiler, so an address that is not used is not even in the APK:
 * e2e/lab/guard.py looks for them after every build.
 */
public final class SpiderLab {

    public static final boolean ON = BuildConfig.SPIDER_TESTLAB;
    public static final String MARK = ON ? "spidergram-testlab-build" : "";

    private SpiderLab() {
    }

    /** Made-up accounts of the test servers: 99966XYYYY. No other number is sent anywhere from the bench. */
    public static boolean mayLogIn(String phone) {
        return !ON || phone != null && phone.replaceAll("\\D", "").matches("99966[123]\\d{4}");
    }
}
