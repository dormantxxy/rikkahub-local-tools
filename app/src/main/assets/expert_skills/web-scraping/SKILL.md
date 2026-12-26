---
name: web-scraping
description: Web/API scraping: find endpoints, pagination, dedupe, rate limit, resume
---

# Web Scraping

## 流程
1. 先找公开接口：浏览器 DevTools 看 XHR/Fetch，优先 JSON API。
2. 再看页面结构：HTML 解析用稳定的选择器（避免依赖样式类名）。
3. 翻页与游标：page/pageSize、cursor、lastId，确认终止条件。
4. 去重：按唯一键（id/url）去重，支持断点续跑（记录最后位置）。
5. 清洗：字段类型、空值、编码、时间格式统一。
6. 频率控制：并发不要太高，失败重试带退避，遵守 robots 与站点规则。

## 注意
- 需要登录态时说明 Cookie/Token 的来源与过期处理。
- 输出字段清单与样例。
- 给出异常处理：超时、429、验证码。
