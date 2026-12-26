---
name: android-reverse-engineering
description: Android APK reverse engineering: apktool, smali, jadx, signing, repackaging
---

# Android Reverse Engineering

## 常用工具
- apktool d / b：反编译与回编资源与 smali
- jadx：看 Java 伪代码，定位关键类与调用链
- aapt2 dump badging：包名、版本、权限、入口 Activity
- apksigner / keytool：签名与校验
- adb / su：安装、抓 logcat、看 /proc 与数据库

## 分析流程
1. 看清单：包名、版本、权限、组件、Application 类。
2. 找入口：启动 Activity、初始化逻辑、网络请求与鉴权。
3. 定位关键逻辑：搜索字符串、常量、错误提示，回溯调用链。
4. 改包：先备份原始 APK 与签名信息；改 smali/资源后重新编译、签名。
5. 保数据升级：同签名、同版本号递增，避免清数据。
6. 验证：安装、跑主流程、看 logcat 有无崩溃。

## 注意
- 改包前记录原签名，说明回滚方法。
- 不要删改与目标无关的组件。
- 涉及脱壳、绕过校验的，先说明原理与风险再动手。
