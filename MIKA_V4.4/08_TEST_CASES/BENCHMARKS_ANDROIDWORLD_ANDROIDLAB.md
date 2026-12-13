# AndroidWorld 与 AndroidLab 全量测试计划与环境核验

> 铁律：现有资源（8 GB Windows 云电脑 + MuMu 12 / 1.7 GB VPS）无法直接运行原版 AVD 全量环境时，**必须明确标注 `BLOCKED` 与环境缺口，绝不允许删减验收项或拿 MuMu 子集冒充全量通过**。

## 1. AndroidWorld 全量计划（116 任务 / 20 应用）
- **官方硬前置**：Linux/macOS/Windows 宿主机 + Android Studio AVD（Pixel 6, API 33, `google_apis`, x86_64, 建议 ≥16 GB RAM + KVM 硬件虚拟化）+ `google-research/android_world` Python 环境。
- **环境核验命令**：
  ```bash
  emulator -list-avds
  adb devices -l
  python3 -c "import android_world; print(android_world.__file__)"
  ```
- **当前资源状态核验**：
  - 现有 1.7 GB Linux VPS 无 KVM 与足够内存运行 AVD；现有 8 GB 云电脑为 MuMu 12（非标准 AndroidWorld AVD 镜像，且有 ~1 小时软关机约束）。
  - **状态判定**：全量 116 任务在当前资源下标 `BLOCKED (ENV_NO_AVD_16G)`；MuMu 12 上仅运行可移植免登录子集，单独记录 `mumu_portable_subset_rate`（分母=116，分子=实际跑通数，不冒充全量）。

## 2. AndroidLab 全量计划（138 任务 / 9 应用）
- **官方硬前置**：Docker + Android Emulator（API 33 AVD 镜像）+ `THUDM/Android-Lab` 评测脚手架（建议 ≥16 GB RAM）。
- **环境核验命令**：
  ```bash
  python3 -c "import os; print(os.path.exists('Android-Lab/eval.py'))"
  ```
- **当前资源状态核验**：
  - 现有资源禁新增 Docker 且内存不足以拉起官方镜像，全量 138 任务标 `BLOCKED (ENV_NO_ANDROIDLAB_AVD)`；若后续接入具备 16 GB+ KVM 的测试机，直接按 `tools/eval_bridge/` 接入 Mika Relay 接口跑全量并回填 `FINAL_ACCEPTANCE.md`。
