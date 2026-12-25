# 小果图站 (GuoApp Image)

模块化图站浏览器 Android app，兼容小果（GuoApp）站源模块格式（manifest.json + main.js）。

## 功能
- 内置模块：Cosers爱、每日妹子图；可导入模块 zip
- 模块管理：启用/禁用/卸载（设置页）
- 封面模糊开关（默认开）、地球图标切换图站
- 列表+封面本地缓存，离线秒显，后台核对更新；下拉刷新
- avif 解码（libavif）、WebView 引擎取图绕过 TLS 指纹拦截
- 图集查看：上下滑切图，下载本张/全部到相册

## 构建
需要 JDK 17、Android SDK（platform-34、build-tools r34）、uber-apk-signer。
工具链路径见 build.sh，按本机环境调整后运行 `./build.sh`。

## 结构
- `src/com/guoapp/image/MainActivity.java` — UI 与图片加载
- `src/com/guoapp/image/ModuleEngine.java` — Rhino JS 模块引擎
- `assets/modules/` — 内置模块
- `libs/` — rhino.jar、avif-classes.jar
