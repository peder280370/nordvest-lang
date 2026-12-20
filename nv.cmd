@echo off
rem nv: the Nordvest toolchain. Runs nv.jar, which is looked for beside this file (an installed
rem release) and then in tools\build\libs\ (a checkout, after gradlew :tools:fatJar).
setlocal
set "DIR=%~dp0"
set "JAR=%DIR%nv.jar"
if not exist "%JAR%" set "JAR=%DIR%tools\build\libs\nv.jar"
if not exist "%JAR%" (
    echo nv: nv.jar was not found beside %~f0 1>&2
    exit /b 1
)
set "JAVA=java"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA=%JAVA_HOME%\bin\java.exe"
"%JAVA%" -jar "%JAR%" %*
exit /b %ERRORLEVEL%
