# 品质录入系统 - 安卓客户端（WebView 壳）

把厂内品质录入系统装进安卓 App。数据仍存在厂内电脑，App 只负责显示和录入。

## 特点
- 首次打开输入服务器地址，保存在手机本地，以后自动进入
- 顶部"设置"可随时改地址，"刷新"可重新加载
- 支持拍照 / 选图上传附件
- 允许局域网 HTTP 明文访问

## 云端编译（无需本机 Android SDK）
1. 把本目录所有文件上传到一个 GitHub 仓库（public 或 private 均可）
2. push 到 main/master 分支后，Actions 自动编译
3. 编译完成有两种取件方式：
   - Actions 页面下方的 Artifacts：`品质录入系统-APK`
   - Releases 页面：`品质录入系统.apk`（可直接在手机浏览器下载）

## 本机编译（需 Android SDK）
- JDK 17 + Android SDK Platform 34 + Build Tools
- 命令行执行 `./gradlew assembleDebug`
- 产物：`app/build/outputs/apk/debug/app-debug.apk`

## 目录说明
- `app/src/main/java/com/quality/qms/MainActivity.java` - 主逻辑（地址配置、WebView、文件上传）
- `app/src/main/AndroidManifest.xml` - 权限声明
- `.github/workflows/build-apk.yml` - 云端自动编译配置
