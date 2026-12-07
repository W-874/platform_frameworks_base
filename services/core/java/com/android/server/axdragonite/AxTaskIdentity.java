/* SPDX-License-Identifier: Apache-2.0 */
package com.android.server.axdragonite;

import android.os.Environment;
import android.util.Xml;

import com.android.internal.util.XmlUtils;

import java.io.FileInputStream;

/** Reference-counted publication of an original process and its proc directory. */
final class AxTaskIdentity implements AutoCloseable {
    static final boolean ENABLED = readOptIn();
    static final int AFFINITY = 0, NICE = 1, POLICY = 2;
    static final int MASK = 0, PRIORITY = 1, SCHED = 2, RT_PRIORITY = 3, START = 4;

    private final int mDirectory;
    final int fd;
    final int pid;
    private int mReferences = 1;

    private AxTaskIdentity(int pid, int[] fds) {
        this.pid = pid;
        mDirectory = fds[0];
        fd = fds[1];
    }

    private static boolean readOptIn() {
        try (FileInputStream input = new FileInputStream(Environment.buildPath(
                Environment.getSystemExtDirectory(), "etc", "ax_kernel_manager.xml"))) {
            var parser = Xml.resolvePullParser(input);
            XmlUtils.beginDocument(parser, "kernel-manager");
            return "true".equals(parser.getAttributeValue(null, "originalTaskPlacement"));
        } catch (Exception e) {
            return false;
        }
    }

    static AxTaskIdentity capture(int pid, int uid) {
        if (!ENABLED || pid <= 0 || uid < 0) return null;
        int[] fds = nativeOpenProcess(pid, uid);
        return fds == null ? null : new AxTaskIdentity(pid, fds);
    }

    synchronized AxTaskIdentity retain() {
        if (mReferences == 0) return null;
        mReferences++;
        return this;
    }

    @Override
    public synchronized void close() {
        if (--mReferences == 0) {
            nativeClose(fd);
            nativeClose(mDirectory);
        }
    }

    boolean alive() { return nativeGetState(fd) != null; }
    long startTime() {
        long[] state = nativeGetState(fd);
        return state == null ? -1 : state[START];
    }
    boolean same(AxTaskIdentity other) {
        return other != null && nativeSame(fd, other.fd);
    }
    int[] threads() { return nativeListThreads(mDirectory, fd); }
    int openThread(int tid) { return nativeOpenThread(mDirectory, fd, tid); }

    static native long[] nativeGetState(int fd);
    static native String nativeGetComm(int fd);
    static native boolean nativeChange(int fd, int operation, long[] expected, long[] desired);
    static native boolean nativeSame(int fd, int other);
    static native void nativeClose(int fd);
    private static native int[] nativeOpenProcess(int pid, int uid);
    private static native int[] nativeListThreads(int directory, int process);
    private static native int nativeOpenThread(int directory, int process, int tid);
}
