# BurpShot

中文文档：[README.zh-CN.md](README.zh-CN.md)

BurpShot is a Burp Suite extension for capturing Burp interface and HTTP message evidence as PNG files. It renders Swing components inside the Burp process, so standard captures do not require operating-system screen-recording or accessibility permissions.

## Capabilities

- Capture the current request editor, request and response panes, current Burp tool tab, or the full Burp window.
- Capture an HTTP exchange by its Proxy, Repeater, or extension-history identifier using Burp's native read-only message editors, without changing the visible Burp page.
- Redact and highlight readable editor text, or annotate saved screenshots with pixel-based marks.
- Connect an MCP client to search Burp history, capture screenshots, and retrieve saved images.
- Browse, copy, open, and remove saved screenshots from the BurpShot tab.

## Project files

- `src/burpshot/` contains the Java 17 source code.
- `burpshot.jar` is the packaged Burp extension.
- `build.sh` builds on macOS and Linux.
- `build.ps1` builds on Windows.
- `legacy/BurpShotExt.java` is the previous single-file implementation and is not included in the build.

## Installation

1. In Burp Suite, open **Extensions → Installed** and select **Add**.
2. Choose extension type **Java**, then select `burpshot.jar`.
3. Confirm the extension output contains `BurpShot 2.1 loaded`.

When replacing an existing installation, unload the old extension before loading the new JAR. Burp does not replace an already loaded extension when the JAR file on disk changes.

## Capture from Burp

In a request or response editor, open the context menu and select **Extensions → BurpShot**. The menu provides captures for the current message pane, the request and response pair, the current tool tab, and the full Burp window.

The BurpShot menu bar entry provides direct capture actions for the request and response pair, current tab, or full window. The configurable hotkey defaults to `Ctrl+Alt+S` and captures the request and response pair by default. Its capture range and key combination can be changed in the BurpShot settings tab.

Burp's public Montoya API does not expose insertion points for buttons in the built-in Repeater editor toolbar or the Repeater action bar. BurpShot therefore provides its actions through the context menu, the BurpShot menu, and the hotkey.

## MCP setup

1. In **BurpShot → Settings → LLM / MCP**, enable the MCP service. It listens on `127.0.0.1` and port `9877` by default.
2. Use **Copy JSON configuration** or **Copy Claude Code command** to configure the MCP client.
3. Refresh the client's MCP tools after loading or reloading the extension.

The bearer token is generated on first use and persists in Burp user preferences. Treat it as a credential: anyone with the token can access the MCP tools, including Proxy history. Use **Regenerate token** if it may have been exposed.

## MCP tools

| Tool | Purpose |
| --- | --- |
| `list_requests` | Search Proxy history, recorded Repeater exchanges, and completed HTTP requests sent through other Burp extensions. |
| `get_request` | Read an exchange's request or response text with line numbers. |
| `capture_burp_ui` | Capture the complete live Burp window. The optional `tab_name` temporarily selects a named Repeater tab and restores the prior top-level Burp tab after capture. |
| `capture_http_exchange` | Capture a selected exchange in Burp's native request and response editors, rendered offscreen without switching the visible Burp page. |
| `annotate_image` | Redact or mark a saved image using pixel coordinates. Cropping is rejected for full Burp UI screenshots. |
| `combine_images` | Combine saved screenshots. Full Burp UI screenshots are rejected to preserve their interface context. |
| `list_screenshots` / `get_screenshot` | List saved screenshots or retrieve an image preview. |

### Capturing a response returned by another MCP

For a completed request sent by PortSwigger's MCP, first wait for `send_http1_request` or `send_http2_request` to return a non-null HTTP response. Then use BurpShot `list_requests` with `source=extension` and the target host, and pass the matching ID to `capture_http_exchange` with `show=both`. Use `redact_preset=["credentials"]` when the response may contain cookies or other credentials.

If the send tool returns `httpResponse=null`, there is no completed exchange response to capture. Do not describe a request-only image as a request and response screenshot. Extension-originated exchanges are retained in memory after BurpShot loads, up to 200 items.

`capture_http_exchange` displays the selected request and response in offscreen Burp-native editors. It does not include the Repeater window chrome or its native bottom-right byte and elapsed-time status bar.

### Capturing the Repeater response status

To include Burp's native Repeater response and bottom-right byte and elapsed-time status, the request must already have been sent in Repeater and its Response editor must be populated. Then call `capture_burp_ui` with the Repeater tab name. BurpShot selects that tab for the capture and restores the prior top-level tab afterward.

Creating a Repeater tab with PortSwigger's `create_repeater_tab` or `create_repeater_tab_http2` only places the request in Repeater; it does not send it. PortSwigger's `send_http1_request` and `send_http2_request` send through the extension HTTP API and do not populate a Repeater tab. BurpShot's public API can select a Repeater tab for capture, but cannot send that tab. If no available tool can send the Repeater request, the user must send it first.

## Redaction and annotation

`capture_burp_ui` and `capture_http_exchange` support text-based redaction and highlighting in readable Swing text components. Built-in redaction presets include credentials, personally identifiable information, and host names. If requested redaction matches nothing, the capture is rejected by default.

Tables, labels, and other UI elements that do not expose readable Swing text can be covered with pixel rectangles using `annotate_image`. Coordinates refer to the full-size source image, not the returned preview.

Always inspect the returned preview before using an annotated or redacted screenshot. Text redaction does not cover every Burp-drawn table or label.

## Screenshot storage and settings

Screenshots are saved as PNG files. The default directory is `~/Desktop/burp_shot`, or `~/burp_shot` when the Desktop directory is unavailable. The output directory, file-name pattern, clipboard behavior, scale, hotkey, and image-opening behavior can be changed in the settings tab.

The gallery monitors the output directory for external file changes. Deleting screenshots through the gallery moves them to the system trash when supported; platforms without a supported trash service delete them directly after confirmation.

## Building

The build requires a JDK 17 or later and a Burp Suite installation containing `burpsuite.jar`.

On macOS or Linux:

```sh
./build.sh
```

The script uses Burp's bundled JDK and JAR by default. Set `JAVA_HOME`, `BURP_APP`, or `BURP_JAR` to use alternate locations.

On Windows:

```powershell
powershell -ExecutionPolicy Bypass -File build.ps1
```

If automatic Burp installation detection fails, set the `BURP_JAR` environment variable to the Burp API JAR path and run the script again.

## Security and compatibility

- The MCP server binds only to `127.0.0.1` and requires a bearer token.
- Requests with non-local `Host` or `Origin` headers are rejected.
- MCP image reads are restricted to PNG files inside the configured screenshot directory.
- HTTP request and response data is retained in memory only for the documented Repeater and extension-history capture flows.
- Burp's embedded Chromium and other non-Swing components may render blank through Swing component capture. Repeater and other Swing message editors are supported.

## License

This project is distributed under the MIT License. See [LICENSE](LICENSE) for the license text.
