# AlcoholChecker Android App

WebView ベースのアルコールチェックアプリ。NFC/BLE/シリアル通信ブリッジ + Device Owner 対応。
Device Owner プロビジョニング・リリースフロー詳細・主要コンポーネント表・SharedPreferences は
`AlcoholChecker-map` skill、配信モデルの深掘りは `alcoholchecker-deploy` skill を参照。

## ビルド

- デバッグ: `./gradlew installDebug`
- リリース: CI/CD で自動ビルド (手動ビルドには release.keystore が必要)
- **署名不一致エラー**: リリース署名 APK がある端末には `adb uninstall com.example.alcoholchecker` してからデバッグビルドをインストール

## リリース (CI/CD 自動化済み、dev/prod 配信分離)

`release.yml` が PR (dev 端末へ OTA push) / master push (stable、OTA 発火なし) の両方で
run_number カウンタ共有 (= versionCode 単調増加) で動く。

- `versionName` は patch bump (x.y.Z) を PR に含める (明示指示があるまで major/minor は上げない)

## 社員アプリ (`:employee`・`:phonetenko`)

社員の携帯に入れる別のアプリ。公開用 (`org.ippoan.employee`) と、MDM で配る会社用 (`org.ippoan.employee.ohishi`) があり、中身は同じで ID と名前だけが違う。AlcoholChecker (`app/`) とは互いに依存しない。
ビルドは `employee.yml`。PR では APK を artifact に置くだけで、master に入ると公開用を Play の内部テストに上げる。
会社用を全員 (製品版) に出すのは、公開用で試した版を `employee-play-promote.yml` を手で動かして出すときだけ。出した版は取り消せないので、必ずユーザーに確かめてから動かす。

## 関連リポジトリ

- バックエンド: `rust-alc-api` (Axum + PostgreSQL)
- フロントエンド: `alc-app/web` (Nuxt 4 on Cloudflare Workers)
- シグナリング: `cf-alc-signaling` (Cloudflare Durable Objects)
