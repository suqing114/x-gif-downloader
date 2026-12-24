# X GIF Downloader

一個輕量的 LSPosed / Xposed 模塊，讓 **X (Twitter)** Android 客戶端在**全屏瀏覽 GIF** 時，於右上角三點菜單中顯示「儲存 / 保存」選項，點擊後自動將 X 底層的無聲 MP4 轉換為真正的 **`.gif` 動圖**並保存到系統相冊。

## 功能特色

- **原生介面整合**：直接在 X 全屏媒體瀏覽器的右上角三點菜單中顯示原生「儲存 / 保存」按鈕（自動適配系統語言）。
- **真 `.gif` 動圖輸出**：X 伺服器上的 GIF 實際上是循環播放的 `.mp4` 影片；本模塊內建純 Kotlin MP4 解封裝器 + Android 硬體 `MediaCodec` / OpenGL ES 離屏解碼 + GIF89a（NeuQuant 256 色量化 + LZW 壓縮 + `NETSCAPE2.0` 無限循環）編碼器，直接轉換並輸出為相容性極佳的 `.gif` 動圖，方便直接轉發至微信、QQ、Telegram 等通訊軟體。
- **跨版本動態適配**：整合 [DexKit](https://github.com/LuckyPray/DexKit) + 內建純 Kotlin DEX 掃描器雙重動態定位混淆類與方法，並依 X 版本號快取結果，更新 X 後自動重新適配。
- **零額外儲存權限**：透過 Android `MediaStore` 直接寫入 `Pictures/X/`（`image/gif`）。

## 環境需求

- Android 10 (API 29) 及以上
- LSPosed（或其他相容 Xposed API 82 的框架）
- X Android (`com.twitter.android`)，已於 `12.52.0-prod.01`、`12.53.0-prod.01`（Compose 新架構）實測通過

## 使用方式

1. 前往 [Releases](../../releases) 下載最新 APK 並安裝。
2. 在 **LSPosed** 中啟用 **X GIF Downloader**，確認作用域已勾選 **X (`com.twitter.android`)**。
3. 強制停止並重新開啟 **X**。
4. 點開任意推文中的 GIF 進入全屏瀏覽，點擊右上角三點菜單 `⋮` → **保存 / 儲存**，等待轉檔完成即可在相冊 `Pictures/X/` 查看。

## 自行編譯

```bash
./gradlew assembleRelease
```

編譯完成後的 APK 位於 `app/build/outputs/apk/release/app-release.apk`。
