# ATT v4.8.0-rc.1 快速入門

在倉庫根目錄執行，先把 ATT_HOME 指向解壓後的 Local 套件。使用離線測試資料，執行結果寫到測試套件的 output 目錄。

~~~sh
export ATT_PACKAGE_ROOT="$PWD/examples/migrations/v4.8.0/native-package"
cfg="$PWD/examples/migrations/v4.8.0/runtime/config/config.yaml"
"$ATT_HOME/att.sh" validate flow migration.direct.v1 --config "$cfg" --env SIT --format json
"$ATT_HOME/att.sh" run suite testcase/hk/testcase.yaml --case migration.hk.HK01 --config "$cfg" --env SIT --format json
~~~

第一個指令只驗證 Flow。第二個指令執行 HK01，應回傳 PASS 和 exit 0。查看 summary.caseResults 中的完整 ID。重複 --case 可選多筆，順序依資料來源。Excel 只提供靜態資料。舊活頁簿執行、Snapshot 和 Template 目標已退役。詳見[手工遷移](guides/migration-4.8.0.zh.md)。
