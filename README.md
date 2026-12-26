# DropCore v1.0

PC側ソフト不要・LAN完結・APK約1MB以下の超高速ローカルファイル転送＆クリップボード同期アプリ（Android + Rust）。

## 主な特徴
- **依存ゼロのRustコアエンジン** (`rust/src/main.rs`, `ws.rs`)：外部クレート不使用。256KBチャンクのストリーミング `PUT` 転送と自作RFC 6455 WebSocketを内蔵。
- **PC側インストール不要**：Rustバイナリ内に埋め込んだオフラインWeb UI (`webui.html`) をブラウザで開くだけ（最大3並列ドラッグ＆ドロップ送信、MB/s速度表示、HTTP環境対応ワンクリックコピー＆`Ctrl+V`送信）。
- **QRコード＋4桁PIN認証**：外部ライブラリ不要の自作QRエンコーダ（`QrEncoder.java`）と使い捨てトークンで同一Wi-Fi上の第三者を遮断。
- **mDNS対応 + IP直指定**：`NsdManager` (`_http._tcp`) 公開とLAN IPv4 QRコードを併用。

## GitHub ActionsでのAPKビルド手順
1. このZIPの中身を新しいGitHubリポジトリ（例：`dropcore`）にアップロード（または `git push`）します。
2. リポジトリの **Actions** タブを開き、**Build DropCore APK** ワークフローの完了を待ちます（約1〜2分）。
3. 完了後、**Artifacts** から `DropCore-v1.0-APK`（`DropCore-v1.0.apk`）をダウンロードしてAndroid端末にインストールします。

## 使い方
1. スマホとPCを同じWi-Fi（LAN）に接続します。
2. DropCoreを起動し **「サーバーを開始」** をタップします。
3. PCブラウザで表示されたURLを開くか、QRコードを読み取ります（手動アクセス時は4桁PINを入力）。
4. 受信したファイルは `Download/DropCore` に保存され、ギャラリーにも即時反映されます。
