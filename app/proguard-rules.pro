# Serialization models (instance/mod/mojang/profile) — jangan di-obfuscate,
# kalau tidak, decode JSON (manifest Mojang, daftar instance) rusak di release.
-keep class com.axel.launcher.feature.instance.** { *; }
-keep class com.axel.launcher.feature.modrinth.** { *; }
-keep class com.axel.launcher.feature.minecraft.** { *; }
-keep class com.axel.launcher.feature.music.** { *; }
-keep class com.axel.launcher.feature.touchcontrol.OverlayFeature { *; }
-keep class com.axel.launcher.feature.touchcontrol.ControlButtonLayout { *; }
-keep class com.axel.launcher.feature.touchcontrol.OverlayTheme { *; }
-keep class com.axel.launcher.feature.touchcontrol.CustomButton { *; }
-keep class com.axel.launcher.feature.launch.Fabric* { *; }
-keep class com.axel.launcher.feature.launch.LoaderProfile { *; }
-keep class com.axel.launcher.feature.account.AccountRecord { *; }
-keep class com.axel.launcher.feature.account.AccountRecordserializer { *; }
-keepattributes Signature, InnerClasses, EnclosingMethod

# Jembatan JNI: nama kelas & method harus tetap sama karena dicari dari kode
# native memakai nama (Java_..._nativeStartGame, FindClass CallbackBridge,
# dan RegisterNatives milik libpojavexec.so).
-keep class com.axel.launcher.feature.launch.nativebridge.NativeBridge { *; }
-keep class org.lwjgl.glfw.CallbackBridge { *; }
# Kelas stub Pojav yang dicari native (FindClass + GetStaticMethodID):
# ExitActivity.getAppContext()/showExitMessage(Context,IZ)V dipakai setupExitMethod.
-keep class net.kdt.pojavlaunch.** { *; }

# NewPipeExtractor + dependensi runtime (Rhino JS, nanojson, jsoup) — dipanggil
# lewat refleksi/dinamis oleh extractor YouTube; jangan di-obfuscate di release.
-keep class org.schabi.newpipe.extractor.** { *; }
-keep class org.mozilla.javascript.** { *; }
-keep class com.grack.nanojson.** { *; }
-dontwarn org.mozilla.javascript.**
-dontwarn javax.script.**
-dontwarn org.jsoup.**
