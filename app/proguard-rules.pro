# LocationInfo release 混淆规则
#
# 原则：只保留「按名字/反射被外部找到」的入口，其余（Compose、MIUIX、AndroidX）交给 R8 裁剪。
# 改动后必须真机验证：LSPosed 日志有 hook 安装记录、目标应用能拿到模拟数据。

# ---- LSPosed 模块入口 ----
# META-INF/xposed/java_init.list 按类名加载 com.locationinfo.app.xposed.ModuleEntry；
# 被改名就等于模块失效，所以整个注入侧包全部保留。
-keep class com.locationinfo.app.xposed.** { *; }
-keepclassmembers class com.locationinfo.app.xposed.** { *; }
-dontwarn io.github.libxposed.**

# ---- 配置模型（kotlinx.serialization + 枚举名持久化）----
# AppStore 把枚举的 name 写进 JSON，反序列化时按名字查；不能让 R8 重命名/裁剪这些类与枚举常量。
-keep class com.locationinfo.app.core.model.** { *; }
-keepclassmembers enum com.locationinfo.app.core.model.** { *; }
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepattributes *Annotation*, InnerClasses, Signature, RuntimeVisibleAnnotations

# ---- 高德检索 SDK ----
# com.amap.api.col.* 是混淆过的内部实现，内部互相反射/按名字查表，整包保留最稳（仅 ~0.7MB）。
-keep class com.amap.api.** { *; }
-keep class com.amap.apis.** { *; }
-keep class com.autonavi.** { *; }
-dontwarn com.amap.api.**

# ---- 杂项 ----
-dontwarn org.jetbrains.annotations.**
-dontwarn kotlinx.coroutines.**
