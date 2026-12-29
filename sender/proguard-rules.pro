# 与每次发布的 APK 一起归档 outputs/mapping/release/mapping.txt，按构建 retrace。
-keepattributes SourceFile,LineNumberTable

# VdHelperHandoff 传给 app_process 的完整类名和入口。
-keep,allowoptimization class com.jinyule.mirror.sender.vd.VdHelperMain {
    public static void main(java.lang.String[]);
}
# Shizuku 按 ComponentName 加载 UserService。另一个构造器由常驻助手直接调用。
-keep,allowoptimization class com.jinyule.mirror.sender.vd.VdShellService {
    public <init>(android.content.Context);
    public <init>(android.content.Context,boolean);
}
# 来自另一个 APK 的 Parcelable。保留 CREATOR 所属的外部类关系供类型检查。
-keep class moe.shizuku.api.BinderContainer { *; }
-keep class moe.shizuku.api.BinderContainer$* { *; }

# Manifest 入口由 AAPT 生成。AIDL 的 DESCRIPTOR 是字面量，分派依赖事务号和
# Binder.onTransact。保留跨版本助手对外的接口，Shizuku 客户端无需保留未调用的代理方法。
-keep,allowoptimization interface com.jinyule.mirror.sender.vd.IVd* { *; }

# 跨版本保存的名字（Bundle、PendingIntent、配对会话、SharedPreferences、助手交接）。
# values/valueOf 由 Android 默认规则保留。
-keepclassmembers enum com.jinyule.mirror.sender.MainActivity$Panel,
    com.jinyule.mirror.sender.VdPages$Page,
    com.jinyule.mirror.sender.VdHelperPages$*,
    com.jinyule.mirror.sender.VdSetupFlow$Flow,
    com.jinyule.mirror.sender.CastTips$Kind,
    com.jinyule.mirror.sender.adb.AdbPairingSession$Phase,
    com.jinyule.mirror.sender.adb.AdbPairingFailure,
    com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot$*,
    com.jinyule.mirror.sender.vd.VdHelperHandoff$Reject {
    public static final ** *;
}

# 夹具类型出现在 UI 字段和方法签名中。入口用编译期常量关掉，若以后又有引用，构建要失败。
-checkdiscard class com.jinyule.mirror.sender.TestExtras**,
    com.jinyule.mirror.sender.VdSetupFixtures**,
    com.jinyule.mirror.sender.VdHelperFixture**,
    com.jinyule.mirror.sender.VdHelperFake**,
    com.jinyule.mirror.sender.BreakScan**,
    com.jinyule.mirror.sender.CopyClasses**,
    com.jinyule.mirror.sender.adb.AdbLog$History,
    com.jinyule.mirror.sender.LogFile,
    com.jinyule.mirror.sender.vd.HelperLogFile

# 取景框只用 QR 解码，不应把通用读码器、其他码制和编码器带回 APK。
-checkdiscard class com.google.zxing.MultiFormatReader,
    com.google.zxing.oned.**,com.google.zxing.aztec.**,com.google.zxing.datamatrix.**,
    com.google.zxing.maxicode.**,com.google.zxing.pdf417.**,com.google.zxing.qrcode.encoder.**
