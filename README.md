# HealthRecordsViewer
View today's Health Connect record.  
<img src="https://github.com/user-attachments/assets/3e6c10df-7691-4283-b6e2-c63405cdda8b" alt="App image" height="480">
## License notice
I think it contains code under a different license.

## Google スプレッドシートへの出力

記録画面の「Google スプレッドシートに出力」から、表示中の1日または開始日と終了日を指定します。「出力内容を確認」で保存済みの出力先と追加予定の件数を確認し、記録を送信します。

初回は「出力先を設定」からファイルを選び、既存のタブを選ぶか、名前を入力して新しいタブを作成します。既存のタブには空のタブか出力用のヘッダーがあるタブを使えます。「この出力先を保存」を押すと、次回以降もそのファイルとタブを使います。変更するときは「出力先を変更」から設定画面を開きます。

歩数は終了した日付ごとに1行、体重は測定ごとに1行です。体重の対象日は端末のタイムゾーンで午前4時を境にし、測定日時にはタイムゾーンのオフセットを含めます。出力済みの行は `Record key` 列で判定します。元の記録が変更された場合、追記では既存行を更新しません。取得できる期間は Health Connect の読み取り権限に従います。

### 開発ビルドの Google OAuth 設定

1. Google Cloud プロジェクトで Google Sheets API と Google Picker API を有効にします。
2. Google Auth Platform で OAuth の同意画面と `https://www.googleapis.com/auth/drive.file` スコープを設定します。テスト公開の場合は使用する Google アカウントをテストユーザーに追加します。
3. OAuth クライアントに Android アプリを登録します。パッケージ名は `co.yyyanico.healthrecordsviewer` で、SHA-1 は対象ビルドの署名証明書のものを使います。`./gradlew :app:signingReport` で確認できます。
