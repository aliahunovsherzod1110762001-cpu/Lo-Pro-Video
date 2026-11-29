@echo off
rem Builds the APK and writes the full log to build-log.txt
cd /d "%~dp0"
if not defined JAVA_HOME if exist "C:\Program Files\Android\Android Studio\jbr\bin\java.exe" set "JAVA_HOME=C:\Program Files\Android\Android Studio\jbr"
echo Building... please wait (first build downloads libraries, 3-10 min)
call gradlew.bat assembleDebug --console=plain > build-log.txt 2>&1
if errorlevel 1 (echo BUILD FAILED>> build-log.txt & echo BUILD FAILED) else (echo BUILD OK>> build-log.txt & echo BUILD OK: app\build\outputs\apk\debug\app-debug.apk)
