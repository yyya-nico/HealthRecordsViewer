# HealthRecordsViewer
View today's Health Connect record.  
<img src="https://github.com/user-attachments/assets/3e6c10df-7691-4283-b6e2-c63405cdda8b" alt="App image" height="480">
## License notice
I think it contains code under a different license.

## Google スプレッドシートへの同期

記録画面の「Google スプレッドシートに同期」から「同期内容を確認」を押すと、保存済みの同期先と追加予定の件数を確認できます。「同期する」を押すと対象の記録を追記します。

歩数はシート内の最新の歩数日付より後の、昨日までの日別合計を追加します。体重はシート内の最新の体重測定日時より後の測定を追加します。同じ種類の記録がシートにない場合は、Health Connect の権限で取得できる範囲から同期します。既存行は `Record key` 列で重複を確認します。同期済みの記録に修正が入った場合、シート上の行は手動で修正できます。

初回は「同期先を設定」からファイルを選び、空のタブかこのアプリが作成したテーブルのあるタブを選びます。新しいタブを作成することもできます。「この同期先を保存」を押すと、次回以降もそのファイルとタブを使います。

タブの作成時、または空のタブへの初回同期時に、Google スプレッドシートのテーブルを作成します。テーブル名は `Health_Records` で、同じファイルにその名前がある場合は `Health_Records_2` のように番号が付きます。同じファイルの別タブでは `=SUM(Health_Records[Steps])`、別ファイルでは `=IMPORTRANGE("同期先ファイルのURL", "Health_Records[#ALL]")` のように参照できます。

`Date` は日付型、`Weight (kg)` は数値型です。以前のバージョンが文字列で出力した日付は、新しい記録を追記する際に日付型へ変換します。体重の記録日は端末のタイムゾーンで午前4時を境にし、測定日時にはタイムゾーンのオフセットを含めます。

### 開発ビルドの Google OAuth 設定

1. Google Cloud プロジェクトで Google Sheets API と Google Picker API を有効にします。
2. Google Auth Platform で OAuth の同意画面と `https://www.googleapis.com/auth/drive.file` スコープを設定します。テスト公開の場合は使用する Google アカウントをテストユーザーに追加します。
3. OAuth クライアントに Android アプリを登録します。パッケージ名は `co.yyyanico.healthrecordsviewer` で、SHA-1 は対象ビルドの署名証明書のものを使います。`./gradlew :app:signingReport` で確認できます。
