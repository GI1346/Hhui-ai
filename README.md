# H辉Ai · Android 移动绘图客户端

专为 `https://soonstudio.ai/` 中转站定制的安卓原生壳 + 离线高清 UI 绘图 App，完整适配以下 4 款模型及各自协议与分辨率/比例参数：

- **gpt-image-2.6-1k**：OpenAI Images API（1K 标准 8 种比例、质量、背景透明、图生图编辑与 Chat 回退）
- **gpt-image-2.6-flare**：OpenAI GPT-Image-2.6 Flare（1K / 2K / 自定义 16 倍数像素、6 档质量、3 档构图规划深度 `complexity`、PNG/WEBP/JPEG/SVG/GIF 动图参数）
- **gpt-image-2.6-sunburst**：OpenAI GPT-Image-2.6 Sunburst（旗舰精修，完整支持 2.6 全量参数与多图参考编辑）
- **gemini-nano-banana-3**：Google Gemini Native `:generateContent` 协议（含 OpenAI Chat 兼容切换、全部 14 种官方宽高比、1K/2K/4K/8K 分辨率档位、最多 14 张参考图）

## 方式一：零环境 GitHub Actions 云端一键出 APK（推荐）
1. 在 GitHub 新建一个私有仓库（Private Repo）。
2. 将本压缩包解压后的全部文件上传到仓库根目录（确保包含 `.github/workflows/build-apk.yml`）。
3. 打开仓库的 **Actions** 页面，等待约 2 分钟编译完成。
4. 在 Artifacts 中下载 **H辉Ai-Android-APK**，解压得到 `H辉Ai-debug.apk` 传到安卓手机直接安装即可。

## 方式二：本地 Android Studio 打包
1. 使用 Android Studio（Ladybug 2024.2+，JDK 17）直接打开本文件夹。
2. 等待 Gradle Sync 完成。
3. 点击顶部菜单 **Build → Build Bundle(s) / APK(s) → Build APK(s)**，即可在 `app/build/outputs/apk/debug/` 得到安装包。

## 首次使用
安装打开 **H辉Ai** 后，进入底部「设置」页，填入你在 `https://soonstudio.ai/` 创建的 API Key 并点击保存即可直连出图（原生 Kotlin `OkHttpClient` 发包，无浏览器跨域限制；支持一键保存原图至系统相册 `Pictures/H辉Ai`）。
