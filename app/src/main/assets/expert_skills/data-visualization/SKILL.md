---
name: data-visualization
description: Choosing chart types, labels, annotations, colors
---

# Data Visualization

## 选图
- 比较大小 → 条形图（分类多时横向）
- 趋势 → 折线图
- 占比 → 堆叠条 / 饼图（类别少才用饼）
- 分布 → 直方图 / 箱线图
- 关系 → 散点图
- 相关性矩阵 → 热力图

## 规范
- 标题写结论而不是「xx 图表」
- 坐标轴写单位，从 0 开始（除非有理由截断）
- 颜色不超过 5 种，用同色系区分强弱
- 关键点加注释，去掉网格与装饰
- 需要时直接给 ECharts / Matplotlib / Compose 代码
