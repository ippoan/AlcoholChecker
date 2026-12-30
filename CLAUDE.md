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

社員の携帯に入れる別のアプリ。公開用 (`org.ippoan.employee`) と、MDM で配る会社用 (`org.ippoan.employee.ohishi2`) があり、中身は同じで ID と名前だけが違う。AlcoholChecker (`app/`) とは互いに依存しない。
配り方 (`phone/**` を master に入れると公開用が動くので、下書きの PR で止めておく):

1. 下書きの PR → `employee.yml` の検査。何も配られない
2. master に入れる → 公開用が Play の内部テストに上がる。versionCode = その回の run_number
3. その版を実機で試し、`employee-play-promote.yml` を手で動かす (`app`・versionCode・ノート)。取り消せないので、毎回ユーザーに確かめてから
   - `app=company` → 会社用が**全員**に出る
   - `app=public` → 公開用が製品版の審査に進み、通ると自動で**一般公開**される (管理対象の公開はオフ)。ストアの説明やポリシーに関わる変更は、先にそちらを直す

手元の試作は `EMPLOYEE_APPLICATION_ID=org.ippoan.employee.trial ./gradlew :employee:assembleDebug` で横に並べて入れる (Play の版とは署名が違い、上書きできない)。
着信の名前の印: ★ = 電話アプリが出した、● = 社員アプリの通知と帯。試すときは「発信者情報のアプリ」を試作に切り替え、終わったら戻す。

## 関連リポジトリ

- バックエンド: `rust-alc-api` (Axum + PostgreSQL)
- フロントエンド: `alc-app/web` (Nuxt 4 on Cloudflare Workers)
- シグナリング: `cf-alc-signaling` (Cloudflare Durable Objects)
