# HealthRecordsViewer
View today's Health Connect record.  
<img src="https://github.com/user-attachments/assets/3e6c10df-7691-4283-b6e2-c63405cdda8b" alt="App image" height="480">
## License notice
I think it contains code under a different license.

## Google スプレッドシートへの出力

記録画面の「Google スプレッドシートに出力」から、表示中の1日または開始日と終了日を指定します。出力先のファイルを選んだあと、「既存のタブを選ぶ」か「新しいタブを作成」を選びます。新規作成では任意の名前を入力でき、作成したタブが出力先になります。既存タブは、空か出力用のヘッダーがある場合に使えます。記録は出力内容の確認画面から送信します。

歩数は終了した日付ごとに1行、体重は測定ごとに1行です。体重の対象日は端末のタイムゾーンで午前4時を境にし、測定日時にはタイムゾーンのオフセットを含めます。出力済みの行は `Record key` 列で判定します。元の記録が変更された場合、追記では既存行を更新しません。取得できる期間は Health Connect の読み取り権限に従います。

### 開発ビルドの Google OAuth 設定

1. Google Cloud プロジェクトで Google Sheets API と Google Picker API を有効にします。
2. Google Auth Platform で OAuth の同意画面と `https://www.googleapis.com/auth/drive.file` スコープを設定します。テスト公開の場合は使用する Google アカウントをテストユーザーに追加します。
3. OAuth クライアントに Android アプリを登録します。パッケージ名は `co.yyyanico.healthrecordsviewer` で、SHA-1 は対象ビルドの署名証明書のものを使います。`./gradlew :app:signingReport` で確認できます。
