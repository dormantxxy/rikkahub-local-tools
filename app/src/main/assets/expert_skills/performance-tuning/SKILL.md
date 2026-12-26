---
name: performance-tuning
description: Measure first: profiling, frame drops, memory, startup, battery
---

# Performance Tuning

先测量，再优化；每次只改一处，并给出前后数据。

## 定位顺序
1. 复现并量化：耗时、帧率、内存、GC、CPU。
2. 采数据：trace、堆栈采样、火焰图、logcat 时间戳。
3. 找热点：Top 函数、频繁分配、主线程阻塞、锁竞争。
4. 优化：算法、缓存、批量、异步、减少分配、懒加载。
5. 对比：同一场景前后数据，确认没有引入回归。

## 常见问题
- 主线程 IO / 数据库 / 网络
- 循环里创建对象、重复解析 JSON
- 列表未复用、图片未压缩
- 过度绘制、布局层级过深

## 输出
问题、证据（数据/堆栈）、改动、前后对比。
