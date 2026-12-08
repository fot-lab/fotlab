package com.sony.wifi.direct;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * Stub for {@code com.sony.wifi.direct.DirectConfiguration} — the current Wi-Fi Direct
 * group configuration. compileOnly: the real class is supplied by the camera's own
 * Android framework at runtime; this stub is never packaged into the APK. Believed to
 * live in {@code /system/framework/wifi-direct.jar}
 * (❔ UNVERIFIED: path inferred, not confirmed against firmware).
 *
 * <p><b>Provenance.</b> Transcribed from the OpenMemories Jasmin stub
 * {@code external/OpenMemories-Framework/stubs/src/main/jasmin/com/sony/wifi/direct/DirectConfiguration.j}
 * plus the four inner-class files {@code DirectConfiguration$*.j}:
 * <ul>
 *   <li>{@code .implements android/os/Parcelable} — 📄 read from source</li>
 *   <li>{@code public static final CREATOR Landroid/os/Parcelable$Creator;} — 📄</li>
 *   <li>{@code describeContents()}, {@code writeToParcel(Parcel,int)}, {@code toString()} — 📄</li>
 *   <li>{@code getSsid / getPreSharedKey / getGoDevAddress / getP2PIfAddress / getIfName /
 *       getNetworkId / getFreq / getOperatingMode} — 📄</li>
 *   <li>inner classes {@code OperatingMode}, {@code GroupCapability}, {@code DeviceCapability},
 *       {@code ConfigurationMethod} — 📄</li>
 * </ul>
 *
 * <p><b>Why Parcelable is declared here (not omitted).</b> Both PMCADemo
 * ({@code WifiDirectActivity.java:57}) and this project's
 * {@code WifiStateMonitor} receive the object as
 * {@code (DirectConfiguration) intent.getParcelableExtra(DirectManager.EXTRA_DIRECT_CONFIG)}.
 * The framework class therefore is a {@code Parcelable}, and the stub must declare the same
 * shape — a stub that omits the interface describes a class the device does not have.
 * 📄 read from source; the cast succeeding on real hardware is ✅ measured via PMCADemo
 * (that app runs), but this project has not isolated the cast in its own build.
 *
 * <p><b>What is intentionally not implemented.</b>
 * <ul>
 *   <li>The parcel <i>layout</i> (field order / types in {@code writeToParcel}) is unknown:
 *       the Jasmin stub carries no method bodies, and nothing in PMCADemo writes one and
 *       reads it back. {@code writeToParcel} is therefore a no-op and {@code createFromParcel}
 *       returns an empty instance. ❔ UNVERIFIED — and harmless, because on device the real
 *       class is loaded from the boot class path (parent-first delegation), so these stub
 *       bodies are never executed.</li>
 *   <li>{@code OperatingMode.P2P_DEVICE} and {@code DeviceCapability.SERVICE_DISCOVERY} exist
 *       in the upstream {@code .j} but carry no {@code ConstantValue} there (they are computed
 *       in {@code <clinit>}), so their numeric values are unknown. They are omitted rather
 *       than guessed. ❔ UNVERIFIED — unused by PMCA today.</li>
 * </ul>
 *
 * <p>Getter return values below are the stub's defaults (0 / null / field values that are
 * never populated); on device the real implementation answers. Never read them as measured
 * camera behaviour.
 */
public class DirectConfiguration implements Parcelable {

    /** 📄 {@code .field public static final CREATOR Landroid/os/Parcelable$Creator;} */
    public static final Parcelable.Creator<DirectConfiguration> CREATOR =
            new Parcelable.Creator<DirectConfiguration>() {
                @Override
                public DirectConfiguration createFromParcel(Parcel source) {
                    // Parcel layout unknown — see class javadoc.
                    return new DirectConfiguration();
                }

                @Override
                public DirectConfiguration[] newArray(int size) {
                    return new DirectConfiguration[size];
                }
            };

    private int networkId;
    private String ssid;
    private String preSharedKey;
    private String goDevAddress;
    private String p2pIfAddress;
    private String ifName;
    private int freq;
    private int operatingMode;

    /**
     * Not part of the upstream signature (the Jasmin stub declares no {@code <init>}; the real
     * class is built from a parcel inside the framework). Present only so {@link #CREATOR} can
     * allocate an instance, and package-private so the stub adds no public constructor the
     * device does not have.
     */
    DirectConfiguration() { /* stub */ }

    /** 📄 upstream {@code describeContents()I}. No special objects in the parcel → 0. */
    @Override
    public int describeContents() {
        return 0;
    }

    /** 📄 upstream {@code writeToParcel(Landroid/os/Parcel;I)V}. Parcel layout unknown → no-op. */
    @Override
    public void writeToParcel(Parcel dest, int flags) {
        /* stub — never executed on device; see class javadoc */
    }

    /** 📄 upstream {@code getNetworkId()I}. */
    public int getNetworkId() {
        return networkId;
    }

    /** 📄 upstream {@code getSsid()Ljava/lang/String;}. */
    public String getSsid() {
        return ssid;
    }

    /** 📄 upstream {@code getPreSharedKey()Ljava/lang/String;}. */
    public String getPreSharedKey() {
        return preSharedKey;
    }

    /** 📄 upstream {@code getGoDevAddress()Ljava/lang/String;} — MAC of the Group Owner. */
    public String getGoDevAddress() {
        return goDevAddress;
    }

    /** 📄 upstream {@code getP2PIfAddress()Ljava/lang/String;} — MAC of the P2P interface. */
    public String getP2PIfAddress() {
        return p2pIfAddress;
    }

    /** 📄 upstream {@code getIfName()Ljava/lang/String;}. */
    public String getIfName() {
        return ifName;
    }

    /** 📄 upstream {@code getFreq()I}. */
    public int getFreq() {
        return freq;
    }

    /** 📄 upstream {@code getOperatingMode()I} — see {@link OperatingMode}. */
    public int getOperatingMode() {
        return operatingMode;
    }

    /** 📄 upstream {@code toString()Ljava/lang/String;}. */
    @Override
    public String toString() {
        return "DirectConfiguration{ssid=" + ssid
                + ", networkId=" + networkId
                + ", freq=" + freq
                + ", operatingMode=" + operatingMode
                + "}";
    }

    /** 📄 {@code DirectConfiguration$OperatingMode.j}. */
    public static class OperatingMode {
        /** 📄 {@code .field public static final GO I = 3} */
        public static final int GO = 3;
        /** 📄 {@code .field public static final P2P_CLIENT I = 2} */
        public static final int P2P_CLIENT = 2;
        // P2P_DEVICE: declared upstream without a ConstantValue → value unknown, omitted.
    }

    /** 📄 {@code DirectConfiguration$GroupCapability.j} — bit indices of the group-capability bit set. */
    public static class GroupCapability {
        /** 📄 {@code P2P_GROUP_OWNER I = 0} */
        public static final int P2P_GROUP_OWNER = 0;
        /** 📄 {@code PERSISTENT_P2P_GROUP I = 1} */
        public static final int PERSISTENT_P2P_GROUP = 1;
        /** 📄 {@code P2P_GROUP_LIMIT I = 2} */
        public static final int P2P_GROUP_LIMIT = 2;
        /** 📄 {@code INTRA_BSS_DISTRIBUTION I = 3} */
        public static final int INTRA_BSS_DISTRIBUTION = 3;
        /** 📄 {@code CROSS_CONNECTION I = 4} */
        public static final int CROSS_CONNECTION = 4;
        /** 📄 {@code PERSISTENT_RECONNECT I = 5} */
        public static final int PERSISTENT_RECONNECT = 5;
        /** 📄 {@code GROUP_FORMATION I = 6} */
        public static final int GROUP_FORMATION = 6;
    }

    /** 📄 {@code DirectConfiguration$DeviceCapability.j} — bit indices of the device-capability bit set. */
    public static class DeviceCapability {
        /** 📄 {@code P2P_CLIENT_DISCOVERABILITY I = 1} */
        public static final int P2P_CLIENT_DISCOVERABILITY = 1;
        /** 📄 {@code CONCURRENT_OPERATION I = 2} */
        public static final int CONCURRENT_OPERATION = 2;
        /** 📄 {@code P2P_INFRASTRUCTURE_MANAGED I = 3} */
        public static final int P2P_INFRASTRUCTURE_MANAGED = 3;
        /** 📄 {@code P2P_DEVICE_LIMIT I = 4} */
        public static final int P2P_DEVICE_LIMIT = 4;
        /** 📄 {@code P2P_INVITATION_PROCEDURE I = 5} */
        public static final int P2P_INVITATION_PROCEDURE = 5;
        // SERVICE_DISCOVERY: declared upstream without a ConstantValue → value unknown, omitted.
    }

    /** 📄 {@code DirectConfiguration$ConfigurationMethod.j} — bit indices of the config-method bit set. */
    public static class ConfigurationMethod {
        /** 📄 {@code USBA I = 0} */
        public static final int USBA = 0;
        /** 📄 {@code ETHERNET I = 1} */
        public static final int ETHERNET = 1;
        /** 📄 {@code LABEL I = 2} */
        public static final int LABEL = 2;
        /** 📄 {@code DISPLAY I = 3} */
        public static final int DISPLAY = 3;
        /** 📄 {@code EXTERNAL_NFC_TOKEN I = 4} */
        public static final int EXTERNAL_NFC_TOKEN = 4;
        /** 📄 {@code INTEGRATED_NFC_TOKEN I = 5} */
        public static final int INTEGRATED_NFC_TOKEN = 5;
        /** 📄 {@code NFC_INTERFACE I = 6} */
        public static final int NFC_INTERFACE = 6;
        /** 📄 {@code PUSH_BUTTON I = 7} */
        public static final int PUSH_BUTTON = 7;
        /** 📄 {@code KEYPAD I = 8} */
        public static final int KEYPAD = 8;
        /** 📄 {@code VIRTUAL_PUSH_BUTTON I = 9} */
        public static final int VIRTUAL_PUSH_BUTTON = 9;
        /** 📄 {@code PHYSICAL_PUSH_BUTTON I = 10} */
        public static final int PHYSICAL_PUSH_BUTTON = 10;
        /** 📄 {@code VIRTUAL_DISPLAY_PIN I = 11} */
        public static final int VIRTUAL_DISPLAY_PIN = 11;
        /** 📄 {@code PHYSICAL_DISPLAY_PIN I = 12} */
        public static final int PHYSICAL_DISPLAY_PIN = 12;
    }
}