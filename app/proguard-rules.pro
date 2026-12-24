# R8 phase B is shrink-only: no optimization (OOM-killed CI runners
# during minify in the 4-ABI era) and no obfuscation, so every class
# and member keeps its source name. That makes the name-based entry
# points below safe by construction; the keeps still matter because
# shrinking alone can delete reflectively reached code.
-dontoptimize
-dontobfuscate

# Native/JNI entry points: RegisterNatives and JNI_OnLoad look these
# up by literal name/signature, invisible to static reachability.
-keep class com.androidharness.app.local.LocalNative { *; }
-keep class com.androidharness.app.local.DeviceTelemetry { *; }
-keep class com.androidharness.app.terminal.Pty { *; }

# Shizuku and libsu instantiate these by class name in another process
# (ComponentName from HarnessUserService::class.java.name; RootService
# bind intent). @Keep already marks them; pin here too so removing an
# annotation cannot silently break privileged shell tiers.
-keep class com.androidharness.app.data.env.HarnessUserService { *; }
-keep class com.androidharness.app.data.env.RootHarnessService { *; }
-keep class com.androidharness.app.data.env.ShizukuCompatMain { *; }
-keep class com.androidharness.app.IHarnessService { *; }
-keep class com.androidharness.app.IHarnessService$* { *; }

# Enum constants are persisted by name in settings/DB rows; shrinking
# must not drop values()/valueOf or rename constants (no obfuscation
# already prevents renaming, this pins reachability).
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
# SPAKE2 registers these private native methods against a literal class name.
-keep class com.androidharness.app.data.env.adb.PairingContext { *; }

# JavaScript calls these methods by name rather than through JVM references.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# WorkManager persists worker class names across app upgrades.
-keepnames class * extends androidx.work.ListenableWorker

# These names are shown in error fallbacks and in the agent's environment
# description, so obfuscating them would change user/model-visible text.
-keepattributes InnerClasses,EnclosingMethod
-keepnames class * extends java.lang.Throwable
-keep class com.androidharness.app.data.env.EnvState { *; }
-keep class com.androidharness.app.data.env.EnvState$* { *; }

# SSH algorithms and security providers instantiate implementations by name.
-keep class com.jcraft.jsch.** { *; }
-keep class org.bouncycastle.** { *; }

# Full protobuf messages use generated accessors through reflection.
-keep class * extends com.google.protobuf.GeneratedMessage { *; }
-keep class * extends com.google.protobuf.GeneratedMessageV3 { *; }
-keep class * extends com.google.protobuf.GeneratedMessageLite { *; }

-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**

# These JSch integrations are optional desktop SSH-agent/Kerberos transports
# or logging adapters. Their dependencies are absent from the existing APK;
# Android SSH/SFTP uses the socket transport and the app's own logger.
-dontwarn com.sun.jna.**
-dontwarn org.ietf.jgss.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.slf4j.**

# Commons Compress supports optional codecs supplied by separate artifacts.
# Neither codec is bundled in the existing APK. The compressor factory
# detects their availability before using the optional implementations.
-dontwarn com.github.luben.zstd.**
-dontwarn org.brotli.dec.**

# --- Round 4 missing-class keep audit (reflection/JNI/service-loader) ---
# Nested JNI callback interfaces: native code resolves onToken/onEvent/
# onOutput by name on the callback object; keeping the outer class does
# not keep nested classes.
-keep class com.androidharness.app.local.LocalNative$* { *; }
-keep class com.androidharness.app.local.DeviceTelemetry$* { *; }
-keep class com.androidharness.app.terminal.Pty$* { *; }

# Room instantiates generated implementations by name suffix
# (AppDatabase_Impl / DAO _Impl) via reflection at databaseBuilder time.
-keep class * extends androidx.room.RoomDatabase { *; }
-keep class com.androidharness.**_Impl { *; }

# kotlinx-serialization: generated $serializer companions are looked up
# reflectively for polymorphic/contextual serializers.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    *** Companion;
}
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class **$$serializer { *; }

# Conscrypt is a JCA provider instantiated by class name and JNI-backed;
# -dontwarn alone does not stop shrinking it away.
-keep class org.conscrypt.** { *; }

# Libraries that load implementations reflectively / via service files /
# in another process. Their consumer rules may cover some of this, but
# shrink-only must not depend on that silently:
# ML Kit dynamic feature loading, CEL runtime, libsu root service,
# Shizuku server/provider, Dhizuku, sora editor language registry,
# Play feature delivery split loading, JavaScriptEngine sandbox service.
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit** { *; }
-keep class dev.cel.** { *; }
-keep class com.topjohnwu.superuser.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class com.rosan.dhizuku.** { *; }
-keep class io.github.rosemoe.sora.** { *; }
-keep class com.google.android.play.core.** { *; }
-keep class androidx.javascriptengine.** { *; }

# ServiceLoader provider names in META-INF/services must stay valid.
-adaptresourcefilecontents META-INF/services/*

# Loop-breaker / loop-guard state: enum names and error-class strings
# surface in run-activity diagnostics, steering text, and copied
# reports; shrinking must not drop the card state classes or the
# policy that produces them even if a call site is refactored away.
-keep class com.androidharness.app.agent.LoopBreakerInfo { *; }
-keep class com.androidharness.app.agent.LoopBreakerAction { *; }
-keep class com.androidharness.app.agent.LoopGuard { *; }
-keep class com.androidharness.app.agent.LoopGuardStage { *; }
-keep class com.androidharness.app.agent.LoopGuardReason { *; }
-keep class com.androidharness.app.agent.LoopGuardVerdict { *; }
-keep class com.androidharness.app.agent.DeterministicToolFailureLoop { *; }

# Missing classes from first R8 run (4.1-87 release, run 51623310082):
# optional/transitive references absent at runtime by design.
-dontwarn android.app.ActivityThread
-dontwarn com.google.api.expr.v1alpha1.**
-dontwarn java.beans.**
-dontwarn kotlin.Cloneable$DefaultImpls

# --- Round 9 keeps audit (reflection/serialization/JNI, shrink-only) ---
# WorkManager instantiates workers reflectively via the
# (Context, WorkerParameters) constructor and persists the class name
# across upgrades. -keepnames alone only pins the name of a class
# that survives shrinking; it does not keep the class or constructor.
-keep class * extends androidx.work.ListenableWorker {
    <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Native code resolves callback methods by literal name/signature on
# the runtime implementation class (local_model.cpp onToken,
# local_chat.cpp onEvent/onWarning/onOutput/onProgress). Keeping the
# nested interfaces does not by itself pin the anonymous-object
# overrides, which Kotlin code never calls directly.
-keep class * implements com.androidharness.app.local.LocalNative$Callback { *; }
-keep class * implements com.androidharness.app.local.LocalNative$ChatCallback { *; }
-keep class * implements com.androidharness.app.local.LocalNative$BenchmarkCallback { *; }
# SPAKE2 companion (create/nativeConstructor holder) beside the
# already-kept outer class.
-keep class com.androidharness.app.data.env.adb.PairingContext$* { *; }

# CompressorStreamFactory detects/loads codec providers by class name
# and ServiceLoader (XZ via org.tukaani.xz, bzip2/gzip internally);
# the Linux-environment and code-graph archive paths depend on it.
# The zstd/brotli dontwarns above stay: those codecs are not bundled.
-keep class org.apache.commons.compress.** { *; }
-keep class org.tukaani.xz.** { *; }

# Legacy credential migration reads EncryptedSharedPreferences once;
# security-crypto is backed by Tink, which registers primitives and
# key managers reflectively. Shrinking either away would silently
# break the one-time migration read (KeyStoreManager).
-keep class androidx.security.crypto.** { *; }
-keep class com.google.crypto.tink.** { *; }

# Guava (CEL transitive) loads its Finalizer by literal class name
# from FinalizableReferenceQueue; nothing references it statically.
-keep class com.google.common.base.internal.Finalizer { *; }

# Generic signatures/exceptions: reflective generic resolution
# (serializers, CEL, WorkManager) must see the same types as debug.
-keepattributes Signature,Exceptions
# Generated serializers construct @Serializable classes through the
# synthetic mask constructor; pin constructors beside the Companion/
# $$serializer keeps above so a persisted-JSON type cannot lose its
# construction path if a decode call site is refactored.
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    <init>(...);
}

# --- Round 13 keeps/packaging audit (device-risk, shrink-only) ---
# DeviceHardware, not DeviceTelemetry, holds the external fun:
# device_info.cpp exports Java_..._local_DeviceHardware_neuralDevices
# and System.loadLibrary("harness_device") runs from its init. The
# DeviceTelemetry keep above names the plain telemetry class in the
# same file, which has no native methods; @Keep on DeviceHardware
# covered it, but pin it here like every other JNI holder so the
# annotation is not the only thing between shrinking and a broken
# neural-device probe.
-keep class com.androidharness.app.local.DeviceHardware { *; }

# Safety net for every current and future JNI holder: a class with
# native methods is resolved by literal name (Java_... symbol or
# RegisterNatives), so neither it nor its native methods may shrink
# away even if a call site is refactored. The explicit keeps above
# stay; this only adds the generic floor.
-keepclasseswithmembers class * {
    native <methods>;
}

# Optional transitive deps referenced by kept Tink/Commons Compress
# classes but not bundled; those code paths never run on Android.
-dontwarn com.google.api.client.http.**
-dontwarn org.joda.time.**
-dontwarn org.objectweb.asm.**
