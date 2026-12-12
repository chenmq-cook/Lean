# 数据与第三方组件

本仓库的 Lean 源码和随附项目文档使用 MIT 许可证，见 [LICENSE](LICENSE)。

## 食物与运动

- data/foods.json 含 335 项。325 项选自项目原有的两广、广东、家常菜、烧烤及常见分量估算，另有 10 项基础食材与配方示例。每条记录的 src 字段标注来源或估算方式。
- 原项目的完整食物库、成分表整理数据、品牌网页抓取结果及原始缓存未随仓库分发。请在添加外部数据前核实使用及再分发条件，保留出处和许可说明。
- data/exercises.json 提供运动强度参考值。饮食与运动数值用于个人记录，实际摄入和消耗因配方、份量和运动强度而异。

## 运行环境

Electron、Chromium 及其依赖遵循各自的许可证。Windows 构建保留运行时随附的 LICENSE 和 LICENSES.chromium.html，Lean 的许可证位于 resources/app/LICENSE。
