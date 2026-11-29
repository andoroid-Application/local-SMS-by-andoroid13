SMSGate 共有SMS Androidアプリ（会話形式UI版）
==========================================

このプロジェクトは、SMSGate Android の Local API を利用する Android アプリです。
従来の「送信フォーム＋受信履歴一覧」から、一般的なSMSアプリに近い会話形式の画面へ変更しています。
https://sms-gate.app/
からapkをダウンロードしてから使ってください。

主な変更点
----------
- SMSの受信履歴を電話番号ごとにまとめた会話一覧
- 会話を開くと、吹き出し形式でメッセージを表示
- 会話画面からその相手へ返信
- 「新しいメッセージ」から電話番号を指定して新規送信
- 会話一覧の検索欄
- 電話番号を国内形式（09012345678）に統一して比較し、本文と受信日時が同じ重複メッセージを除外
  （受信と送信の区別は維持）
- 受信通知に相手の名前・電話番号・本文を表示し、タップでその会話を開く
- 通知の「返信」ボタンからインラインで直接返信
- 通知の「PiPで返信」ボタンから返信画面をピクチャーインピクチャーで表示
- 既存のSMSGate Local API（/inbox、/message）と受信通知監視サービスを維持

制限・注意
----------
- SMSGate の /inbox が返す最大100件を表示します。APIが送信済みSMSを返さない構成の場合、
  送信済みメッセージは送信したアプリの実行中のみ会話画面に仮表示されます。
- SMSGate APIの応答フィールド名や日時形式が環境ごとに異なる場合、解析部分の調整が必要です。
- 現在の接続先・Basic認証情報は MainActivity.kt と SmsMonitorService.kt に設定されています。
  実際のSMSGate環境に合わせて変更してください。
- Basic認証情報をAPKに埋め込む方式です。APKを第三者へ配布しないでください。
- HTTPの平文通信を使用しています。信頼できるローカルネットワーク内でのみ利用してください。
- SMS送信は実際の通信料金が発生する場合があります。送信先を確認してから送信してください。
- AndroidサブユーザーからSMSGate Local Serverのアドレスへ接続できる必要があります。
  127.0.0.1 は端末自身を指すため、SMSGateが別ユーザー空間・別端末で動作する環境では、
  実際に到達可能なIPアドレスへ変更してください。

設定
----
app/src/main/java/jp/example/smsgateshare/SmsApi.kt の35~37行目の SERVER / USERNAME / PASSWORD
をSMSGateの設定に合わせてください（アプリ全体で共用しています）。
現在は
    private const val SERVER = "http://127.0.0.1:8080"
    private const val USERNAME = "sms"
    private const val PASSWORD = "12345678"
に設定（仮）されています。

ビルド
------
1. Android Studioでこのフォルダーを開きます。
2. Gradle同期を完了させます。
3. Build > Build APK(s) を実行します。
4. APKは app/build/outputs/apk/debug/app-debug.apk に出力されます。

このZIPにはAndroid Studio用のソースプロジェクトを含みます。APK自体ではありません。
