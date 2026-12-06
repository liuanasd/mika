# 端侧轻量图标框检测（去壳版 OmniParser）模型放置说明

`IconBoxDetector` 仅打包轻量 ONNX Runtime Mobile（约几 MB），**不在 APK 内内置 500MB+ Florence-2 或 `.onnx` 模型权重**。

- **优雅降级（默认）**：当设备未部署权重文件时，`IconBoxDetector` 自动在 `< 1ms` 内平滑降级为「实时 UI 树 + 端侧 ML Kit OCR」，绝不崩溃或阻塞启动。
- **按需启用图标框检测**：将量化后的 YOLOv8 图标检测权重命名为 `icon_detect.onnx`，推入应用私有目录：

```powershell
adb push icon_detect.onnx /data/local/tmp/icon_detect.onnx
adb shell run-as com.wangzan101.mika sh -c "mkdir -p files/models && cp /data/local/tmp/icon_detect.onnx files/models/icon_detect.onnx"
```
