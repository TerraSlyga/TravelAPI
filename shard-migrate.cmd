@echo off
setlocal EnableDelayedExpansion

set "SCRIPT_DIR=%~dp0"
pushd "%SCRIPT_DIR%"

if "%JAVA_HOME%"=="" (
    if exist "%USERPROFILE%\.jdks\openjdk-27\bin\java.exe" (
        set "JAVA_HOME=%USERPROFILE%\.jdks\openjdk-27"
    )
)
if not "%JAVA_HOME%"=="" (
    set "PATH=%JAVA_HOME%\bin;%PATH%"
)

set "APP_JAR="
for %%F in ("target\*.jar") do (
    echo %%~nxF | findstr /I /V "\.original$" >nul
    if not errorlevel 1 (
        set "APP_JAR=%%F"
    )
)

if "%APP_JAR%"=="" (
    echo Building TravelAPI JAR... 1>&2
    call "%SCRIPT_DIR%mvnw.cmd" -q -DskipTests package
    if errorlevel 1 (
        popd
        exit /b 1
    )
    for %%F in ("target\*.jar") do (
        echo %%~nxF | findstr /I /V "\.original$" >nul
        if not errorlevel 1 (
            set "APP_JAR=%%F"
        )
    )
)

java -jar "%APP_JAR%" --migrate-sql %*
set "EXIT_CODE=%ERRORLEVEL%"
popd
exit /b %EXIT_CODE%
