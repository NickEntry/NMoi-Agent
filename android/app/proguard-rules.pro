# R8 规则（D635）。
#
# 只写"改名就会坏"的那几样。Compose / 协程 / androidx 自带 consumer 规则，不在这儿重复；
# 重复一份只会跟上游漂移。

# JNI（crates/ffi/src/jni_bridge.rs）：.so 里的符号名就是
# `Java_com_nmoi_agent_ui_NativeBridge_<方法名>`，类名或方法名被改掉一个字符，
# 122 个 native 方法就一个都找不到（UnsatisfiedLinkError，启动即崩）。
# 整个类连成员一起保留：`NativeBridge` 是 Kotlin `object`，INSTANCE 字段也要在。
-keep class com.nmoi.agent.ui.NativeBridge { *; }

# 任何带 native 方法的类：类名与 native 方法名都不能改（标准规则）。
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# 清单里的组件由 AGP 自动保留；这里只剩一条手写的按名查找：
# `TerminalService` 里 `Class.forName("com.nmoi.agent.MainActivity")`。
-keep class com.nmoi.agent.MainActivity { *; }
