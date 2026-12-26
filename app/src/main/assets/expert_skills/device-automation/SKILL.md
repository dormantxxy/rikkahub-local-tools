---
name: device-automation
description: Root/Shizuku device automation scripts: idempotent, safe, verifiable
---

# Device Automation

## 原则
- 幂等：重复执行结果一致。
- 先读后写：改配置前先备份原值。
- 最小权限：能用 Shizuku 就不上 root。
- 可回滚：给出恢复命令。

## 脚本结构
1. 检查前置条件（权限、路径、工具是否存在）。
2. 备份当前状态。
3. 执行修改。
4. 验证结果（读回配置或检查进程）。
5. 失败时回滚。

## 危险操作
删除、清数据、改系统设置前，先说明影响与回滚方法。
