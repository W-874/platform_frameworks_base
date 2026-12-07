/* SPDX-License-Identifier: Apache-2.0 */
package com.android.server.axdragonite;

import android.os.Process;
import android.util.SparseArray;

import static com.android.server.axdragonite.AxTaskIdentity.*;

/** Only original task handles are used for discovery, scheduling, and restoration. */
final class AxBoundUiPlacement {
    private static final int RT_POLICY = Process.SCHED_RR | Process.SCHED_RESET_ON_FORK;
    private final AxTaskIdentity mProcess;
    private final long mMask;
    private final long mWorkerMask;
    private final SparseArray<Thread> mWorkers = new SparseArray<>();
    private Thread mMain;
    private Thread mRender;
    private long mLastDiscovery = -1000;
    private boolean mTriedRealtime;
    private long mRealtimeUntil = Long.MAX_VALUE;

    AxBoundUiPlacement(AxTaskIdentity identity, long mask, long workerMask) {
        mProcess = identity == null ? null : identity.retain();
        mMask = mask;
        mWorkerMask = workerMask;
    }

    boolean sameProcess(AxTaskIdentity identity) {
        return mProcess != null && mProcess.same(identity);
    }

    private static final class Thread {
        final int fd;
        final long selected;
        long[] affinityBefore, affinityAfter, niceBefore, niceAfter, policyBefore, policyAfter;

        Thread(int fd, long selected) { this.fd = fd; this.selected = selected; }

        static Thread place(int fd, long mask) {
            if (fd < 0) return null;
            long[] state = nativeGetState(fd);
            if (state == null || (state[MASK] & mask) == 0) {
                nativeClose(fd);
                return null;
            }
            long selected = state[MASK] & mask;
            Thread thread = new Thread(fd, selected);
            if (selected != state[MASK]) {
                long[] desired = state.clone();
                desired[MASK] = selected;
                if (!nativeChange(fd, AFFINITY, state, desired)) {
                    nativeClose(fd);
                    return null;
                }
                thread.affinityBefore = state;
                thread.affinityAfter = desired;
            }
            return thread;
        }

        boolean alive() { return nativeGetState(fd) != null; }

        void boostFair() {
            if (niceBefore != null) return;
            long[] state = nativeGetState(fd);
            if (state == null || state[SCHED] != Process.SCHED_OTHER
                    || state[PRIORITY] <= Process.THREAD_PRIORITY_DISPLAY
                    || state[PRIORITY] >= Process.THREAD_PRIORITY_BACKGROUND) return;
            long[] desired = state.clone();
            desired[PRIORITY] = Process.THREAD_PRIORITY_DISPLAY;
            if (nativeChange(fd, NICE, state, desired)) {
                niceBefore = state;
                niceAfter = desired;
            }
        }

        void stopFair() {
            if (niceBefore != null) nativeChange(fd, NICE, niceAfter, niceBefore);
            niceBefore = niceAfter = null;
        }

        boolean boostRealtime() {
            long[] state = nativeGetState(fd);
            if (state == null || state[SCHED] != Process.SCHED_OTHER) return false;
            long[] desired = state.clone();
            desired[SCHED] = RT_POLICY;
            desired[RT_PRIORITY] = 1;
            if (!nativeChange(fd, POLICY, state, desired)) return false;
            policyBefore = state;
            policyAfter = desired;
            return true;
        }

        void stopRealtime() {
            if (policyBefore != null) nativeChange(fd, POLICY, policyAfter, policyBefore);
            policyBefore = policyAfter = null;
        }

        void restore() {
            stopRealtime();
            stopFair();
            if (affinityBefore != null) nativeChange(fd, AFFINITY, affinityAfter, affinityBefore);
            nativeClose(fd);
        }
    }

    long refresh(long now, boolean game) {
        if (mProcess == null || !mProcess.alive()) return Long.MAX_VALUE;
        int interval = game ? AxUiPlacement.GAME_DISCOVERY_INTERVAL_MS : 200;
        if (now - mLastDiscovery < interval) return mLastDiscovery + interval;
        mLastDiscovery = now;
        if (mMain != null && !mMain.alive()) {
            mMain.restore();
            mMain = null;
            mRealtimeUntil = Long.MAX_VALUE;
        }
        if (game) {
            refreshGame();
        } else {
            if (mMain == null) mMain = Thread.place(mProcess.openThread(mProcess.pid), mMask);
            if (mRender != null && !mRender.alive()) {
                mRender.restore();
                mRender = null;
            }
            if (mRender == null) {
                int[] tids = mProcess.threads();
                if (tids != null) for (int tid : tids) {
                    if (tid == mProcess.pid) continue;
                    int fd = mProcess.openThread(tid);
                    if (fd < 0) continue;
                    if (!"RenderThread".equals(nativeGetComm(fd))) {
                        nativeClose(fd);
                        continue;
                    }
                    mRender = Thread.place(fd, mMask);
                    if (mRender != null) break;
                }
            }
        }
        return now + interval;
    }

    private void refreshGame() {
        for (int i = mWorkers.size() - 1; i >= 0; i--) {
            Thread thread = mWorkers.valueAt(i);
            String comm = nativeGetComm(thread.fd);
            long mask = roleMask(comm);
            if ((thread.selected & mask) == 0) {
                thread.restore();
                mWorkers.removeAt(i);
            }
        }
        int[] tids = mProcess.threads();
        if (tids == null) return;
        for (int tid : tids) {
            if (tid == mProcess.pid || mWorkers.indexOfKey(tid) >= 0) continue;
            int fd = mProcess.openThread(tid);
            if (fd < 0) continue;
            long mask = roleMask(nativeGetComm(fd));
            Thread thread = Thread.place(fd, mask);
            if (thread != null) mWorkers.put(tid, thread);
        }
        if (mWorkers.size() == 0) {
            if (mMain != null) mMain.restore();
            mMain = null;
        } else if (mMain == null) {
            mMain = Thread.place(mProcess.openThread(mProcess.pid), mMask);
        }
    }

    private long roleMask(String comm) {
        if (comm == null) return 0;
        return switch (AxUiPlacement.gameThreadRole(comm)) {
            case 1 -> mMask;
            case 2 -> mWorkerMask;
            default -> 0;
        };
    }

    long reconcileRealtime(long now) {
        if (!mTriedRealtime && mMain != null) {
            mTriedRealtime = true;
            if (mMain.boostRealtime()) mRealtimeUntil = now + 48;
        }
        if (mRealtimeUntil <= now) stopRealtime();
        return mRealtimeUntil;
    }

    void stopRealtime() {
        if (mMain != null) mMain.stopRealtime();
        mRealtimeUntil = Long.MAX_VALUE;
    }

    void boostFairPriority() {
        if (mMain != null) mMain.boostFair();
        if (mRender != null) mRender.boostFair();
    }

    void stopFairBoost() {
        if (mMain != null) mMain.stopFair();
        if (mRender != null) mRender.stopFair();
    }

    void restore() {
        for (int i = 0; i < mWorkers.size(); i++) mWorkers.valueAt(i).restore();
        mWorkers.clear();
        if (mRender != null) mRender.restore();
        if (mMain != null) mMain.restore();
        mRender = mMain = null;
        if (mProcess != null) mProcess.close();
    }
}
