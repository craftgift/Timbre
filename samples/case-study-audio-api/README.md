# 匿名案例：授权音频 API

教学案例，不对应任何真实平台。演示接口源的完整流程：搜索 → 详情 → 章节 → 播放地址解析。

- 域名为占位符（`api.example.com` / `cdn.example.com`），内置本地 mock 数据，无网络也能跑通。
- 签名/令牌只写“按服务方文档生成”：接入真实服务时使用服务方公开授权的 API 与文档，不逆向未公开接口。
- 登录态由宿主托管注入（见 [../sandbox-api.md](../sandbox-api.md)），脚本不读取、不拼接 Cookie。
- 不绕过付费墙、访问控制、防盗链或任何技术措施。合规要求见 [../LEGAL_AND_PRIVACY.md](../LEGAL_AND_PRIVACY.md)。

## 离线验证

```sh
node samples/case-study-audio-api/case-study.test.cjs
```

测试用本地 mock 验证搜索、章节、播放地址三阶段契约。
