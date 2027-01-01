# Porter, Shizuku/Sui and libsu instantiate these by class name in the privileged process.
# The AIDL interface itself may be renamed: both ends are in this APK and it is addressed by its descriptor string.
-keep class org.qaqrevival.amr.privileged.PrivilegedService { <init>(...); }
-keep class org.qaqrevival.amr.privileged.RootServiceHost { <init>(...); }

-keep class org.qaqrevival.amr.unity.NativeKernels { native <methods>; }
-keep class org.qaqrevival.amr.unity.NativeArchives { native <methods>; }
# Called from native code by name.
-keep interface org.qaqrevival.amr.unity.NativeArchives$Listener { *; }
# The library is always there on a phone. What does its work on a computer stays out of the APK.
-assumevalues class org.qaqrevival.amr.unity.NativeKernels { boolean getAvailable() return true; }

# Move renamed classes into one flat package.
-repackageclasses

# Archive libraries reflectively load optional codecs.
-dontwarn org.brotli.dec.**
-dontwarn com.github.luben.zstd.**
-dontwarn org.objectweb.asm.**
-dontwarn org.apache.commons.compress.**
-dontwarn org.slf4j.**
-dontwarn javax.xml.**
-dontwarn org.tukaani.xz.**
