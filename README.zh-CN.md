# BurpShot

BurpShot 是一个 Burp Suite Java 扩展，用于把 Burp 界面和 HTTP 证据保存为 PNG。截图在 Burp 进程内部通过 Swing 绘制完成，常规截图不需要 macOS 屏幕录制或辅助功能权限。

## 功能

- 截取当前请求面板、请求与响应、当前 Burp 标签页或整个 Burp 窗口。
- 按 Proxy、Repeater 或扩展请求历史 ID，使用 Burp 原生只读编辑器截取指定 HTTP 交换，不切换当前页面。
- 对可读文本打码、框选和编号，也可以对已有 PNG 做像素级标注。
- 通过 MCP 让 LLM 搜索 Burp 历史、生成截图并读取保存的图片。
- 在 BurpShot 标签页浏览、复制、打开和管理截图。

## 安装

1. 打开 Burp Suite：**Extensions → Installed → Add**。
2. 类型选择 **Java**，选择 Release 中的 `burpshot.jar`。
3. 在扩展输出中确认出现 `BurpShot 2.1 loaded`。

替换已经加载的版本时，请先卸载旧扩展，再加载新的 JAR。Burp 不会自动替换已经加载的扩展。

## 在 Burp 中截图

在请求或响应编辑器中打开右键菜单，选择 **Extensions → BurpShot**，可以截取当前面板、请求+响应、当前标签页或整个窗口。

Burp 顶部菜单栏中的 **BurpShot** 菜单也提供“请求 + 响应”“当前标签页”和“整个窗口”三个入口。默认热键是 `Ctrl+Alt+S`，默认截取请求+响应；热键和截图范围可以在设置页修改。

Burp 的公开 Montoya API 没有提供向 Repeater 内置工具栏插入按钮的接口，因此 BurpShot 使用右键菜单、顶部菜单和热键作为入口。

## MCP 配置

1. 进入 **BurpShot → 设置 → LLM / MCP**，勾选启用 MCP 服务。默认只监听 `127.0.0.1:9877`。
2. 点击“复制 JSON 配置”或“复制 Claude Code 命令”，将配置粘贴到 MCP 客户端。
3. 重新加载扩展后，刷新客户端的 MCP 工具列表。

令牌第一次使用时生成并保存在 Burp 用户偏好中。令牌等同于密码，拿到令牌的程序可以读取 Proxy 历史；怀疑泄露时请点击“重新生成令牌”。

## MCP 工具

| 工具 | 作用 |
| --- | --- |
| `list_requests` | 搜索 Proxy 历史、Repeater 记录和其他扩展通过 Burp HTTP API 发出的请求。 |
| `get_request` | 读取请求或响应文本，并返回行号。 |
| `list_burp_tabs` | 列出 Burp 的窗口和各级工具标签页，并标出你当前看到的是哪一页。消息编辑器的视图标签（Pretty、Raw、Hex、Inspector 等）不在列表里，但截图里照常显示，保持你上次选的视图。 |
| `capture_burp_ui` | 截取完整的 Burp 窗口。传入 `page`（例如 `["Repeater", "3"]`、`["Proxy", "HTTP history"]`）时在后台截取指定页面：在内存里切换、绘制，再立刻切回，屏幕上不会出现切换，Burp 在后台也能截。不传 `page` 时截取当前显示的页面。 |
| `capture_http_exchange` | 使用 Burp 原生请求/响应编辑器离屏截图，不切换当前 Burp 页面。 |
| `annotate_image` | 按像素坐标对已保存图片打码、画框和添加说明。 |
| `combine_images` | 拼接普通截图；完整 Burp 界面截图会被拒绝，以免丢失 Burp 上下文。 |
| `list_screenshots` / `get_screenshot` | 列出截图，或把一张截图作为图片返回给 LLM 查看。 |

### 截取 MCP 发包后的响应

使用 PortSwigger 官方 MCP 发包后，必须等待 `send_http1_request` 或 `send_http2_request` 返回非空 HTTP 响应。然后调用 BurpShot：

1. `list_requests`，设置 `source=extension` 并按目标主机过滤。
2. 找到本次请求的 ID。
3. 调用 `capture_http_exchange`，设置 `show=both`。

如果发送工具返回 `httpResponse=null`，就没有可截取的完整响应，不能把请求单独称为请求+响应截图。

### 截取 Repeater 右下角耗时和字节数

`capture_http_exchange` 是离屏编辑器截图，不包含 Repeater 右下角的原生字节数和耗时状态栏。要保留这个状态栏，必须满足：

- 请求已经在 Repeater 中实际发送；
- Response 编辑器已经显示响应；
- 调用 `capture_burp_ui`，设置 `page=["Repeater", "<标签名>"]`。这一步在后台完成，不会切换你当前看的页面。

`create_repeater_tab` 和 `create_repeater_tab_http2` 只创建标签，不会发送请求。`send_http1_request` 和 `send_http2_request` 通过扩展 HTTP API 发包，也不会把响应写回 Repeater。BurpShot 可以选择 Repeater 标签并截图，但没有发送该标签请求的公开 API；如果没有可用的发送工具，需要用户先点击 Send。

## 打码和标注

截图默认不打码。MCP 说明会告诉 LLM：截图用于内部报告，保留原样即可；只有用户明确要求隐藏某些内容时（例如“把 Cookie 打码”“把域名遮住”），才只对这些内容打码。

`capture_burp_ui` 和 `capture_http_exchange` 支持在可读 Swing 文本组件中按文本打码和高亮。内置预设包括凭据、个人信息和主机名。

表格、标签或其他没有暴露文本组件的界面元素，可以用 `annotate_image` 按像素矩形遮挡。坐标以完整原图为准，不是 MCP 返回的缩略预览坐标。

文本打码不能覆盖 Burp 绘制的所有表格和标签，所以打码或标注后，LLM 应先用 `get_screenshot` 看一眼再使用。

## 图片 token

截图工具只返回保存路径和尺寸，不返回图片，一次截图只消耗 LLM 几十个 token。保存的文件始终是原始分辨率。LLM 需要查看时，`get_screenshot` 返回长边 1024 像素的缩略图，一张 Burp 窗口约 1,000 个 token；要看清小字可以传 `max_edge`。截图工具也可以传 `return_image=true`，直接附带这张缩略图。

## 构建

需要 JDK 17 或更高版本，以及 Burp Suite 安装目录中的 `burpsuite.jar`。

macOS / Linux：

```sh
./build.sh
```

Windows：

```powershell
powershell -ExecutionPolicy Bypass -File build.ps1
```

构建脚本默认使用 Burp 自带的 JDK 和 API JAR，也可以通过 `JAVA_HOME`、`BURP_APP` 或 `BURP_JAR` 指定路径。

## 安全与兼容性

- MCP 服务只绑定 `127.0.0.1`，并要求 Bearer 令牌。
- 非本机 `Host` 或 `Origin` 请求会被拒绝。
- MCP 读取图片时只能访问截图目录中的 PNG 文件。
- Burp 内置 Chromium 等非 Swing 组件可能无法通过 Swing 绘制；Repeater 等 Swing 消息编辑器受支持。

## 许可证

本项目使用 MIT License，详见 [LICENSE](LICENSE)。
