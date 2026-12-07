// SPDX-License-Identifier: Apache-2.0

package org.uwuaosp.hardware.power.lease;

import org.uwuaosp.hardware.power.lease.IOwnedPowerLease;

@VintfStability
interface IOwnedPowerExtension {
    /** Reports whether this HAL can apply the named timed vote. */
    boolean isHintSupported(in @utf8InCpp String hint);

    /** Creates an independent vote token. Losing the owner Binder releases its vote. */
    IOwnedPowerLease openLease(in IBinder owner);
}
