// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

/** Quantization helpers for two-way volume sync between iOS and Android's integer media steps. */
final class VolumeSync {
    private VolumeSync() { }

    /** Nearest Android stream step for a normalized 0..1 volume level. */
    static int toStep(float volume, int maxVolume) {
        if (maxVolume <= 0) return 0;
        int step = Math.round(volume * maxVolume);
        if (step < 0) return 0;
        if (step > maxVolume) return maxVolume;
        return step;
    }

    /** Normalized 0..1 level actually applied to Android after integer step quantization. */
    static float quantize(float volume, int maxVolume) {
        if (maxVolume <= 0) return volume;
        return toStep(volume, maxVolume) / (float) maxVolume;
    }

    /** Whether Android's current normalized level differs from the last sent level by a real step. */
    static boolean hasChanged(float current, float sent, int maxVolume) {
        if (sent < 0) return true;
        if (maxVolume <= 0) return current != sent;
        return Math.abs(current - sent) > 0.55f / maxVolume;
    }

    /**
     * Tracks macOS iDroid Speakers isolation bound to a verified headset address across the
     * guest Bluetooth ACL and Android's physical A2DP route, plus a short-lived one-shot
     * stale-echo filter for non-zero pre-transition speaker levels when returning to unpinned
     * built-in speaker sync.
     */
    static final class MacSpeakerSync {
        /**
         * Bound on how long an already in-flight non-zero pre-transition guest volume packet
         * may be suppressed after reseeding macOS Speaker. Because guest/audio/idroid_audio.c
         * applies host seeds without reporting them back, any pending expectation expires
         * promptly, and zero-volume / mute records are never suppressed.
         */
        static final long STALE_ECHO_WINDOW_MS = 500L;

        private boolean guestBtActive;
        private String isolatedAddress;
        private String hostA2dpAddress;
        private float expectedStaleLevel = -1f;
        private long staleExpiresAtMs;

        private static String normalizeAddress(String address) {
            if (address == null || address.isEmpty()) return null;
            return address.toUpperCase(java.util.Locale.ROOT);
        }

        synchronized boolean isolated() {
            return guestBtActive
                    || (isolatedAddress != null && isolatedAddress.equals(hostA2dpAddress));
        }

        /**
         * Updates guest ACL and physical Android A2DP route states, binding speaker isolation
         * to the verified headset address. Speaker isolation activates only when a supported
         * macOS Bluetooth audio session is active (or a persisted guest-only manual Disconnect
         * matches Android's current A2DP headset), stays latched across a guest-only disconnect
         * while that same physical headset remains connected, and clears immediately if A2DP
         * disconnects or switches directly to a different (host-only) headset without an
         * intervening empty-route callback.
         * Returns true only when isolation transitions from true to false.
         */
        synchronized boolean updateRoutes(boolean supported, boolean guestBt,
                                          String guestAddress, String hostA2dpAddr) {
            return updateRoutes(supported, guestBt, guestAddress, hostA2dpAddr, null);
        }

        synchronized boolean updateRoutes(boolean supported, boolean guestBt,
                                          String guestAddress, String hostA2dpAddr,
                                          String latchedDisconnectAddr) {
            boolean wasIsolated = isolated();
            if (!supported) {
                guestBtActive = false;
                hostA2dpAddress = null;
                isolatedAddress = null;
            } else {
                String normGuest = normalizeAddress(guestAddress);
                String normHost = normalizeAddress(hostA2dpAddr);
                String normLatched = normalizeAddress(latchedDisconnectAddr);
                guestBtActive = guestBt;
                hostA2dpAddress = normHost;
                if (normHost == null) {
                    isolatedAddress = null;
                } else if (guestBt) {
                    isolatedAddress = normGuest != null ? normGuest : normHost;
                } else if (normLatched != null && normLatched.equals(normHost)) {
                    isolatedAddress = normLatched;
                } else if (isolatedAddress != null && !isolatedAddress.equals(normHost)) {
                    // Android switched directly to another headset without an empty-route callback.
                    isolatedAddress = null;
                }
            }
            boolean nowIsolated = isolated();
            if (nowIsolated) clearStaleExpectation();
            return wasIsolated && !nowIsolated;
        }

        /**
         * Records a single identifiable non-zero pre-transition speaker level that may still
         * be in flight when macOS Speaker is seeded with Android's live speaker volume,
         * expiring after {@link #STALE_ECHO_WINDOW_MS}. Zero-volume / mute records are never
         * armed or suppressed so an immediate mute or return to zero always applies.
         */
        synchronized void onSeededAfterTransition(float priorGuestLevel, float seedLevel,
                                                  int maxVolume, long nowMs) {
            if (priorGuestLevel > 0f && toStep(priorGuestLevel, maxVolume) > 0
                    && hasChanged(priorGuestLevel, seedLevel, maxVolume)) {
                expectedStaleLevel = priorGuestLevel;
                staleExpiresAtMs = nowMs + STALE_ECHO_WINDOW_MS;
            } else {
                clearStaleExpectation();
            }
        }

        synchronized void clearStaleExpectation() {
            expectedStaleLevel = -1f;
            staleExpiresAtMs = 0L;
        }

        /**
         * Consumes a single exact-match non-zero pre-transition stale echo within the
         * transition window. Intentional zero-volume / mute records, expired windows, and
         * non-matching updates always clear the expectation and return false.
         */
        synchronized boolean consumeStaleEcho(float guestLevel, int maxVolume, long nowMs) {
            if (expectedStaleLevel < 0f) return false;
            float stale = expectedStaleLevel;
            long expiresAt = staleExpiresAtMs;
            clearStaleExpectation();
            if (nowMs >= expiresAt) return false;
            if (guestLevel <= 0f || toStep(guestLevel, maxVolume) == 0) return false;
            return !hasChanged(guestLevel, stale, maxVolume);
        }
    }
}
