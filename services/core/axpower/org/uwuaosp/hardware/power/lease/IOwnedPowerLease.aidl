// SPDX-License-Identifier: Apache-2.0

package org.uwuaosp.hardware.power.lease;

@VintfStability
interface IOwnedPowerLease {
    /** Replaces this token's vote. Generations must strictly increase; deadlines use uptime. */
    boolean replace(in long generation, in @utf8InCpp String hint, in long deadlineUptimeMs);

    /** Cancels only the acknowledged generation on this token. Repeated or stale cancels are no-ops. */
    void cancel(in long generation);
}
