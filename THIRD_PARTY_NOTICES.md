# 第三方声明

本项目自身以 [Apache License 2.0](LICENSE) 发布。发布物（APK）中包含以下第三方组件，
其版权归各自所有者，并受各自的许可条款约束。

## Google ML Kit Barcode Scanning 17.3.0

- 用途：条码/二维码解码（捆绑式离线模型，识别在设备本地完成）
- 版权：Copyright Google LLC
- 许可：[ML Kit Terms of Service](https://developers.google.com/ml-kit/terms)、
  [Google APIs Terms of Service](https://developers.google.com/terms)
- 组件内部还包含其自带的第三方库与模型文件（含 TensorFlow Lite 等），
  相应许可声明随依赖包内的 `META-INF/LICENSE`、`META-INF/NOTICE` 等文件一并打包进 APK。

## AndroidX / Google Play services 基础库

- 组件：`com.google.android.gms:play-services-tasks` 等 ML Kit 的传递依赖
- 许可：Apache License 2.0

---

如需完整文本，请参见 APK 内的 `META-INF/` 目录下随依赖一起打包的 LICENSE / NOTICE 文件，
或访问上述链接。若你在分发本项目修改版时新增了依赖，请同步补充到本文件。
