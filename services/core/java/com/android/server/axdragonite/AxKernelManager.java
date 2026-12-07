/*
 * Copyright 2025-2026 AxionOS
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.server.axdragonite;

import android.os.Environment;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.util.Slog;
import android.util.SparseArray;
import android.util.Xml;

import com.android.internal.util.XmlUtils;

import google.hardware.power.extension.pixel.IPowerExt;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.function.Consumer;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

/** Loads the device's Axion policy and submits all scene requests to its Power HAL. */
final class AxKernelManager {
    static final int NONE = 0;
    static final int LIGHT = 1;
    static final int HEAVY = 2;
    private static final String TAG = "AxKernelManager";
    private static final String HAL_SERVICE = "android.hardware.power.IPower/default";
    private static final String[] CPU_HINTS = {null, "AX_DRAGONITE_LIGHT", "AX_DRAGONITE_HEAVY"};
    private static final String GPU_RENDERING_HINT = "AX_DRAGONITE_GPU_RENDERING";
    private static final String CAMERA_CPUSET_HINT = "AX_DRAGONITE_CAMERA_CPUSET";
    private static final String TOP_APP_CPUSET_HINT = "AX_DRAGONITE_TOP_APP_CPUSET";
    private static final String BACKGROUND_CPUSET_HINT = "AX_DRAGONITE_BACKGROUND_CPUSET";
    static final String GOVERNOR = "ax_dragonite_cpu_governor";
    static final String CPU_PROFILE = "ax_dragonite_cpu_profile";
    static final String GPU_PROFILE = "ax_dragonite_gpu_profile";
    private static final String CPU_PERFORMANCE = "AX_DRAGONITE_CPU_PERFORMANCE";
    private static final String GPU_PERFORMANCE = "AX_DRAGONITE_GPU_PERFORMANCE";
    private static final String GOVERNOR_PERFORMANCE = "AX_DRAGONITE_GOVERNOR_PERFORMANCE";
    private static final String GOVERNOR_POWERSAVE = "AX_DRAGONITE_GOVERNOR_POWERSAVE";
    private static final String[] MODES = {
        CPU_PERFORMANCE, GPU_PERFORMANCE, GOVERNOR_PERFORMANCE, GOVERNOR_POWERSAVE
    };

    private static final class ProductPolicy {
        static final File FILE = new File(Environment.getProductDirectory(), "etc/ax_dragonite.xml");
    }

    record Scene(int level, int durationMs, boolean placeUi, boolean boostRendering,
            boolean limitCameraCpuset, boolean limitTopAppCpuset, boolean limitBackgroundCpuset) {}

    final SparseArray<Scene> scenes = new SparseArray<>();
    private final AxPowerVote mCpuVote = new AxPowerVote(SystemClock::uptimeMillis);
    private final AxPowerVote mGpuVote = new AxPowerVote(SystemClock::uptimeMillis);
    private final AxPowerVote mCameraVote = new AxPowerVote(SystemClock::uptimeMillis);
    private final AxPowerVote mTopAppVote = new AxPowerVote(SystemClock::uptimeMillis);
    private final AxPowerVote mBackgroundVote = new AxPowerVote(SystemClock::uptimeMillis);
    final boolean foregroundGame;
    final long performanceMask;
    final long gameWorkerMask;
    private final boolean mRequireOwnedPower;
    private boolean mHasRenderingScenes;
    private boolean mRenderingSupported;
    private boolean mHasCameraScenes;
    private boolean mCameraSupported;
    private boolean mHasTopAppScenes;
    private boolean mTopAppSupported;
    private boolean mHasBackgroundScenes;
    private boolean mBackgroundSupported;
    private IPowerExt mHal;
    private AxPowerLeaseTransport mOwnedPower;
    private AxPowerVote.Boost mBoost;
    private IBinder.DeathRecipient mDeathRecipient;
    private int mSupportedModes;
    private int mActiveModes;
    private int mRequestedModes;

    void setProfiles(String governor, String cpu, String gpu, boolean enabled) {
        mRequestedModes = 0;
        if (!enabled) return;
        if ("performance".equals(cpu)) mRequestedModes |= 1;
        if ("performance".equals(gpu)) mRequestedModes |= 1 << 1;
        if ("performance".equals(governor)) mRequestedModes |= 1 << 2;
        if ("powersave".equals(governor)) mRequestedModes |= 1 << 3;
    }

    void onHalDied(IBinder binder) {
        if (mHal != null && (mHal.asBinder() == binder
                || (mOwnedPower != null && mOwnedPower.binder() == binder))) disconnect();
    }

    private void disconnect() {
        if (mHal != null) mHal.asBinder().unlinkToDeath(mDeathRecipient, 0);
        if (mOwnedPower != null) {
            mOwnedPower.binder().unlinkToDeath(mDeathRecipient, 0);
            mOwnedPower = null;
            // Tokens belong to the old HAL endpoint. Never cancel their generations on a
            // newly attached endpoint, even when it supports the same hint names.
            mCpuVote.forgetOwned();
            mGpuVote.forgetOwned();
            mCameraVote.forgetOwned();
            mTopAppVote.forgetOwned();
            mBackgroundVote.forgetOwned();
        }
        mHal = null;
        mBoost = null;
        mRenderingSupported = false;
        mCameraSupported = false;
        mTopAppSupported = false;
        mBackgroundSupported = false;
    }

    static boolean isConfigured() {
        return ProductPolicy.FILE.isFile();
    }

    private AxKernelManager(long performanceMask, long gameWorkerMask, boolean foregroundGame,
            boolean requireOwnedPower) {
        this.foregroundGame = foregroundGame;
        this.performanceMask = performanceMask;
        this.gameWorkerMask = gameWorkerMask;
        mRequireOwnedPower = requireOwnedPower;
    }

    static AxKernelManager load() throws IOException, XmlPullParserException {
        if (!isConfigured()) return null;
        try (FileInputStream input = new FileInputStream(ProductPolicy.FILE)) {
            XmlPullParser parser = Xml.newPullParser();
            parser.setInput(input, null);
            return parse(parser, AxKernelConfigLoader.loadPlacementMask("uiPlacement"),
                    AxKernelConfigLoader.loadPlacementMask("gameWorkerPlacement"));
        }
    }

    private static AxKernelManager parse(XmlPullParser parser, long performanceMask,
            long gameWorkerMask) throws IOException, XmlPullParserException {
        XmlUtils.beginDocument(parser, "dragonite");
        AxKernelManager manager = new AxKernelManager(performanceMask, gameWorkerMask,
                Boolean.parseBoolean(parser.getAttributeValue(null, "foregroundGame")),
                Boolean.parseBoolean(parser.getAttributeValue(null, "ownedPowerLeases")));
        final int depth = parser.getDepth();
        while (XmlUtils.nextElementWithin(parser, depth)) {
            if (!"scene".equals(parser.getName())) {
                throw new XmlPullParserException("Expected scene rule");
            }
            int id = Integer.parseInt(parser.getAttributeValue(null, "id"));
            if (manager.scenes.get(id) != null) {
                throw new XmlPullParserException("Duplicate scene " + id);
            }
            Scene scene = parseScene(parser, id);
            manager.mHasRenderingScenes |= scene.boostRendering();
            manager.mHasCameraScenes |= scene.limitCameraCpuset();
            manager.mHasTopAppScenes |= scene.limitTopAppCpuset();
            manager.mHasBackgroundScenes |= scene.limitBackgroundCpuset();
            manager.scenes.put(id, scene);
        }
        return manager;
    }

    static Scene parseScene(XmlPullParser parser, int id) throws XmlPullParserException {
        int duration = Integer.parseInt(parser.getAttributeValue(null, "durationMs"));
        int level = switch (parser.getAttributeValue(null, "level")) {
            case "light" -> LIGHT;
            case "heavy" -> HEAVY;
            default -> throw new XmlPullParserException("Invalid boost level");
        };
        if (id <= 0 || duration < 100 || duration > 1500) {
            throw new XmlPullParserException("Invalid scene " + id);
        }
        String gpuProfile = parser.getAttributeValue(null, "gpuProfile");
        if (gpuProfile != null && !"rendering".equals(gpuProfile)) {
            throw new XmlPullParserException("Invalid GPU profile for scene " + id);
        }
        return new Scene(level, duration,
                Boolean.parseBoolean(parser.getAttributeValue(null, "placeUi")), gpuProfile != null,
                Boolean.parseBoolean(parser.getAttributeValue(null, "limitCameraCpuset")),
                Boolean.parseBoolean(parser.getAttributeValue(null, "limitTopAppCpuset")),
                Boolean.parseBoolean(parser.getAttributeValue(null, "limitBackgroundCpuset")));
    }

    // Called on the Dragonite worker only.
    boolean apply(int level, long until, long gpuUntil, long cameraUntil, long topAppUntil,
            long backgroundUntil,
            Consumer<IBinder> onHalDied) {
        try {
            boolean reconnect = mHal == null;
            if (reconnect) {
                IBinder binder = ServiceManager.checkService(HAL_SERVICE);
                if (binder == null) return false;
                IBinder extension = binder.getExtension();
                if (extension == null) return false;
                AxPowerLeaseTransport owned = null;
                if (mRequireOwnedPower) {
                    if (!IPowerExt.DESCRIPTOR.equals(extension.getInterfaceDescriptor())) {
                        return false;
                    }
                    // An opted-in product must never issue a legacy timed vote or cancellation
                    // when the optional extension is missing or cannot be attached.
                    owned = AxPowerLeaseTransport.attach(extension);
                    if (!owned.isHintSupported(CPU_HINTS[LIGHT])
                            || !owned.isHintSupported(CPU_HINTS[HEAVY])) return false;
                }
                IPowerExt hal = IPowerExt.Stub.asInterface(extension);
                int supported = 0;
                for (int i = 0; i < MODES.length; i++) {
                    if (hal.isModeSupported(MODES[i])) supported |= 1 << i;
                }
                boolean rendering = mHasRenderingScenes
                        && isHintSupported(hal, owned, GPU_RENDERING_HINT);
                boolean camera = mHasCameraScenes && isHintSupported(hal, owned, CAMERA_CPUSET_HINT);
                boolean topApp = mHasTopAppScenes && isHintSupported(hal, owned, TOP_APP_CPUSET_HINT);
                boolean background = mHasBackgroundScenes
                        && isHintSupported(hal, owned, BACKGROUND_CPUSET_HINT);
                // Capture the dead endpoint itself: an old attachment's queued callback must
                // not disconnect a replacement attached to the same public Power extension.
                IBinder.DeathRecipient recipient = new IBinder.DeathRecipient() {
                    @Override
                    public void binderDied() {
                        onHalDied.accept(extension);
                    }

                    @Override
                    public void binderDied(IBinder who) {
                        onHalDied.accept(who);
                    }
                };
                extension.linkToDeath(recipient, 0);
                try {
                    if (owned != null) owned.binder().linkToDeath(recipient, 0);
                } catch (RemoteException e) {
                    extension.unlinkToDeath(recipient, 0);
                    throw e;
                }
                mHal = hal;
                mOwnedPower = owned;
                mBoost = owned == null ? hal::setBoost : null;
                mDeathRecipient = recipient;
                mSupportedModes = supported;
                mRenderingSupported = rendering;
                mCameraSupported = camera;
                mTopAppSupported = topApp;
                mBackgroundSupported = background;
            }
            final int requested = mRequestedModes & mSupportedModes;
            final int previous = reconnect ? mSupportedModes & ~requested : mActiveModes;
            // Enable replacements first so governor changes need not visit schedutil in between.
            for (int i = 0; i < MODES.length; i++) {
                final int bit = 1 << i;
                if ((requested & bit) != 0 && (reconnect || (previous & bit) == 0)) {
                    mHal.setMode(MODES[i], true);
                }
            }
            for (int i = 0; i < MODES.length; i++) {
                final int bit = 1 << i;
                if ((previous & bit) != 0 && (requested & bit) == 0) {
                    mHal.setMode(MODES[i], false);
                }
            }
            mActiveModes = requested;
            boolean applied = applyVote(mCpuVote, CPU_HINTS[level], until, reconnect);
            applied &= applyVote(mGpuVote,
                    mRenderingSupported && gpuUntil != 0 ? GPU_RENDERING_HINT : null,
                    gpuUntil, reconnect);
            applied &= applyVote(mCameraVote,
                    mCameraSupported && cameraUntil != 0 ? CAMERA_CPUSET_HINT : null,
                    cameraUntil, reconnect);
            applied &= applyVote(mTopAppVote,
                    mTopAppSupported && topAppUntil != 0 ? TOP_APP_CPUSET_HINT : null,
                    topAppUntil, reconnect);
            applied &= applyVote(mBackgroundVote,
                    mBackgroundSupported && backgroundUntil != 0 ? BACKGROUND_CPUSET_HINT : null,
                    backgroundUntil, reconnect);
            return applied;
        } catch (RemoteException | SecurityException e) {
            Slog.w(TAG, "Power HAL extension unavailable", e);
            disconnect();
            return false;
        }
    }

    private static boolean isHintSupported(IPowerExt hal, AxPowerLeaseTransport owned, String hint)
            throws RemoteException {
        return owned != null ? owned.isHintSupported(hint) : hal.isBoostSupported(hint);
    }

    private boolean applyVote(AxPowerVote vote, String hint, long until, boolean reconnect)
            throws RemoteException {
        if (mOwnedPower != null) return vote.applyOwned(mOwnedPower, hint, until);
        vote.apply(mBoost, hint, until, reconnect);
        return true;
    }

    void dump(PrintWriter pw) {
        pw.println("  performanceMask=0x" + Long.toHexString(performanceMask));
        pw.println("  hint=" + mCpuVote.hint() + " expiresUptime=" + mCpuVote.until()
                + " halConnected=" + (mHal != null) + " ownedPowerRequired=" + mRequireOwnedPower
                + " ownedPowerConnected=" + (mOwnedPower != null));
        pw.println("  gpuHint=" + mGpuVote.hint() + " expiresUptime=" + mGpuVote.until()
                + " renderingSupported=" + mRenderingSupported);
        pw.println("  cpusetHintUntil: camera=" + mCameraVote.until()
                + " topApp=" + mTopAppVote.until() + " background=" + mBackgroundVote.until());
        for (int i = 0; i < MODES.length; i++) {
            int bit = 1 << i;
            pw.println("  " + MODES[i] + " requested=" + ((mRequestedModes & bit) != 0)
                    + " supported=" + ((mSupportedModes & bit) != 0)
                    + " active=" + (mHal != null && (mActiveModes & bit) != 0));
        }
    }
}
