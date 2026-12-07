/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.axdragonite;

import android.os.RemoteException;

import org.uwuaosp.hardware.power.lease.IOwnedPowerLease;

import java.util.Objects;
import java.util.function.LongSupplier;

/** Tracks one axis of the worker's aggregate timed power vote. */
final class AxPowerVote {
    interface Boost {
        void setBoost(String hint, int durationMs) throws RemoteException;
    }

    interface LeaseFactory {
        IOwnedPowerLease openLease() throws RemoteException;
    }

    private final LongSupplier mUptime;
    private String mHint;
    private long mUntil;
    private IOwnedPowerLease mToken;
    private long mGeneration;

    AxPowerVote(LongSupplier uptime) {
        mUptime = uptime;
    }

    long until() {
        return mUntil;
    }

    String hint() {
        return mHint;
    }

    void apply(Boost boost, String hint, long until, boolean reconnect) throws RemoteException {
        long now = mUptime.getAsLong();
        if (hint != null && until <= now) hint = null;
        boolean sameHint = Objects.equals(hint, mHint);
        if (!reconnect && sameHint && (hint == null || until == mUntil)) return;

        if (hint != null && sameHint && until < mUntil && mUntil > now) {
            // Repeating a hint can only extend its libperfmgr RequestGroup deadline.
            stop(boost);
            now = mUptime.getAsLong();
            if (until <= now) return;
        }
        if (hint != null) boost.setBoost(hint, (int) (until - now));
        // Acquire a different hint before dropping the old one to keep shared floors voted.
        if (mHint != null && !sameHint) stop(boost);
        mHint = hint;
        mUntil = hint == null ? 0 : until;
    }

    boolean applyOwned(LeaseFactory factory, String hint, long until) throws RemoteException {
        if (hint == null || until <= mUptime.getAsLong()) {
            if (mHint != null) mToken.cancel(mGeneration);
            mHint = null;
            mUntil = 0;
            return true;
        }
        if (hint.equals(mHint) && until == mUntil) return true;
        if (mToken == null) mToken = factory.openLease();
        // The server replaces the vote (including shortening or changing strength) atomically
        // on this token. An earlier cancellation never addresses the replacement generation.
        boolean accepted = mToken.replace(++mGeneration, hint, until);
        mHint = accepted ? hint : null;
        mUntil = accepted ? until : 0;
        return accepted;
    }

    void forgetOwned() {
        mToken = null;
        mGeneration = 0;
        mHint = null;
        mUntil = 0;
    }

    private void stop(Boost boost) throws RemoteException {
        boost.setBoost(mHint, -1);
        mHint = null;
        mUntil = 0;
    }
}
