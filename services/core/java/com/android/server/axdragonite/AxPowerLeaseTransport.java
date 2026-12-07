/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.axdragonite;

import android.os.Binder;
import android.os.IBinder;
import android.os.RemoteException;

import org.uwuaosp.hardware.power.lease.IOwnedPowerExtension;
import org.uwuaosp.hardware.power.lease.IOwnedPowerLease;

/** Optional typed transport attached to the public Power extension Binder. */
final class AxPowerLeaseTransport implements AxPowerVote.LeaseFactory {
    private final IOwnedPowerExtension mExtension;
    private final IBinder mOwner = new Binder();

    private AxPowerLeaseTransport(IOwnedPowerExtension extension) {
        mExtension = extension;
    }

    static AxPowerLeaseTransport attach(IBinder powerExtension) throws RemoteException {
        IBinder binder = powerExtension.getExtension();
        if (binder == null || !IOwnedPowerExtension.DESCRIPTOR.equals(
                binder.getInterfaceDescriptor())) {
            throw new RemoteException("Missing owned power lease extension");
        }
        IOwnedPowerExtension extension = IOwnedPowerExtension.Stub.asInterface(binder);
        int version = extension.getInterfaceVersion();
        if (version < IOwnedPowerExtension.VERSION || (version == IOwnedPowerExtension.VERSION
                && !IOwnedPowerExtension.HASH.equals(extension.getInterfaceHash()))) {
            throw new RemoteException("Incompatible owned power lease extension");
        }
        return new AxPowerLeaseTransport(extension);
    }

    IBinder binder() {
        return mExtension.asBinder();
    }

    boolean isHintSupported(String hint) throws RemoteException {
        return mExtension.isHintSupported(hint);
    }

    @Override
    public IOwnedPowerLease openLease() throws RemoteException {
        return mExtension.openLease(mOwner);
    }
}
