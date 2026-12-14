# Этап 5. Проектирование и тестирование игрового магазина

Java-сервис проводит покупку за COIN и сохраняет заказ, списание, выдачу предметов и аудит в PostgreSQL. Повтор с тем же ключом и теми же параметрами возвращает сохранённый заказ.

## Установка и запуск

Требуются JDK 11+, PostgreSQL 18, клиент `psql` и [драйвер pgJDBC](https://jdbc.postgresql.org/download/) в виде JAR. Для тестов роль PostgreSQL должна иметь право создавать схемы. Выполните из папки `Java/Stage5` в PowerShell.

```powershell
$env:PGHOST = 'localhost'
$env:PGPORT = '5432'
$env:PGDATABASE = 'PracticaShop'
$env:PGUSER = 'your_role'
$credential = Get-Credential -UserName $env:PGUSER -Message 'Пароль PostgreSQL'
$env:PGPASSWORD = $credential.GetNetworkCredential().Password
$env:SHOP_JDBC_URL = "jdbc:postgresql://${env:PGHOST}:${env:PGPORT}/${env:PGDATABASE}"
$env:SHOP_JDBC_JAR = 'C:\path\to\postgresql.jar'

psql -X -v ON_ERROR_STOP=1 -f db/install.sql
psql -X -v ON_ERROR_STOP=1 -c 'SET search_path TO practice_stage5' -f data/seed.sql
.\run.ps1 buy 1 dbeaver-stage5 1:1:270 2:3:80
.\run.ps1 buy 1 dbeaver-stage5 2:3:80 1:1:270
psql -X -v ON_ERROR_STOP=1 -f db/inspect.sql
.\run.ps1 test
Remove-Item Env:PGPASSWORD
```

На свежих данных обе покупки возвращают один номер заказа на 510 COIN. Остаток игрока составляет 490 COIN. Для установки с переносом из уже существующей схемы `practice_v2` запустите `db/migrate_from_v2.sql` сразу после установки схемы, вместо загрузки учебных данных.

Для ручной проверки выполните операторы `db/test_dbeaver.sql` по одному в DBeaver после покупки. Третий оператор должен вернуть SQLSTATE 23514, последний покажет остаток 490 COIN и ноль несогласованных заказов.

Автотесты можно запускать отдельно сразу после настройки подключения. Интеграционный тест использует новые временные схемы. [Сценарии тестирования и результаты](../../docs/stage5/test_scenarios.md).
