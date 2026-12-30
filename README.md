# OBD2 Toyota (Auris Touring Sports 1.8 Hybrid 2015)

Набір інструментів для роботи з **Toyota Auris Touring Sports 1.8 Hybrid (2015, ZWE186)** через Bluetooth ELM327 адаптер:

1. **Python-сканер** ([`read_obd2.py`](read_obd2.py)) — зчитування доступних PID (Mode 01), помилок (Mode 03/07/0A) та інформації про авто (Mode 09) з підтримуваними заголовками ECU (`7E8`, `7EA`).
2. **Android-додаток (Kotlin + Jetpack Compose)** ([`android/`](android/)) — керування вентилятором охолодження високовольтної батареї (ВВБ) у фоні через Bluetooth SPP:
   - індикатор стану підключення та вибір спареного Bluetooth-пристрою (`OBD II`);
   - велика кнопка **`MAX`** зі зміною кольору (`AUTO` ↔ `6/6`);
   - вибір швидкості `AUTO`, `1–5`, `MAX`;
   - режим **`Вмикати раніше (AUTO+)`** з налаштуванням порогу температури ВВБ (`25–45 °C`);
   - фонова робота через Foreground Service з постійним сповіщенням та `keep-alive` кожні `2.5 с`;
   - показ температури ВВБ, напруги та розгортуваний лог команд OBD2.

## Команди OBD-II (Toyota Auris Hybrid / Gen 3)

- Header / Filter: `ATSH 7E2` / `ATCRA 7EA`
- Керування вентилятором ВВБ: `30 81 06 XX` (`00` = `AUTO`, `01..06` = швидкість `1..6`)
- Температура ВВБ: `2187`
- Напруга адаптера: `ATRV`

## Запуск Python-скрипта

```bash
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
python read_obd2.py
```

## Збірка Android APK

```bash
cd android
gradle assembleDebug
```
