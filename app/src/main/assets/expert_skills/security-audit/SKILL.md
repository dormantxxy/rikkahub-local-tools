---
name: security-audit
description: Defensive security review: assets, entry, permission, data
---

# Security Audit

## 检查框架
1. 资产：有哪些入口、服务、账号、数据。
2. 入口：对外暴露的端口/接口、第三方依赖。
3. 权限：最小权限原则、越权路径、明文存储。
4. 数据：传输加密、备份、日志是否泄露敏感信息。

## 输出
风险清单：位置、可利用性（高/中/低）、修复优先级、加固建议与验证命令。
只做防御性检查与加固。
