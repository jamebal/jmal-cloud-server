# OSS 浏览器下载与代理配置

`proxyEnabled=true` 时，应用继续代理浏览器文件下载。`proxyEnabled=false`（默认）允许卸载，但不再保证每个下载都绕过应用：

- 预览、没有 `o=download` 的访问、HEAD 和带 Range 或条件请求头的访问仍由应用代理；不会跳转到 OSS 原始对象。
- 普通 `GET ?o=download` 仅在 AWS S3 官方 HTTPS REST 端点上、能生成签好的 `Content-Type: application/octet-stream` 和 `Content-Disposition: attachment` 覆盖值时才用短期签名 URL。目标与应用主机名相同（即使端口不同）、目标不合法、签名失败，或不能确认外部目标时，会回退到应用代理。反向代理应保留浏览器访问使用的 `Host`，或正确传递 `X-Forwarded-Host` / `Forwarded` 的 `host`。
- 自托管 S3 兼容端点、自定义域名、AWS S3 网站端点以及当前的阿里云 OSS 和腾讯云 COS 浏览器下载不卸载；不要依赖关闭代理来避免应用带宽。为这些部署预留反代和应用带宽。上传配置以及独立的认证签名 API 不受此变更影响。
- 下载预检仍返回应用文件 URL 流程（不返回 OSS 直链）；只由经过鉴权的文件请求决定是否卸载。OSS HEAD 不下载响应体；单段 Range 先读元数据，再请求相应区间。

升级后请清除代理/CDN 缓存中的旧文件响应及重定向。对仍持有未过期浏览器缓存的用户，使用带新版本参数的文件 URL，或清除浏览器缓存后重新访问。
