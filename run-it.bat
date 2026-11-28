@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0"
chcp 65001 >nul

call :load-env
set "ORIG_JAVA_HOME=%JAVA_HOME%"

set "ONLY="
set "EXTRA_ARGS="
set "RAW_ARGS=%*"
if not "%~1"=="" (
  set "FIRST_ARG=%~1"
  if not "!FIRST_ARG:~0,1!"=="-" (
    set "ONLY=%~1"
    for /f "tokens=1,* delims= " %%x in ("!RAW_ARGS!") do set "EXTRA_ARGS=%%y"
  ) else (
    set "EXTRA_ARGS=!RAW_ARGS!"
  )
)

set "MATCHED=0"
set "EXIT_CODE=0"
for /f "usebackq eol=# tokens=1-5 delims=|" %%a in ("%~dp0version-matrix.txt") do (
  call :it %%a %%b "%%c" %%d
  if errorlevel 1 (
    set "EXIT_CODE=!errorlevel!"
    goto :abort
  )
)
if not "%ONLY%"=="" if "!MATCHED!"=="0" (
  echo [ERROR] 未在 version-matrix.txt 中找到版本: %ONLY%
  exit /b 1
)
goto :eof

:abort
exit /b !EXIT_CODE!

:it
  if not "%ONLY%"=="" if not "%ONLY%"=="%~1" goto :eof
  set "MATCHED=1"

  if "%~4"=="25" (
    call :resolve-jdk25
    if errorlevel 1 exit /b !errorlevel!
    set "JAVA_HOME=!JDK25!"
  ) else (
    if defined JDK21_HOME (set "JAVA_HOME=%JDK21_HOME%") else (set "JAVA_HOME=%ORIG_JAVA_HOME%")
  )

  echo === integrationTest for MC %~1 / NeoForge %~2 ===

  if exist build\classes rmdir /s /q build\classes
  if exist build\libs rmdir /s /q build\libs
  if exist build\resources rmdir /s /q build\resources
  if exist build\reports\integrationTest\%~1 rmdir /s /q build\reports\integrationTest\%~1
  if exist build\test-results\integrationTest\%~1 rmdir /s /q build\test-results\integrationTest\%~1

  call gradlew.bat integrationTest --no-configuration-cache %EXTRA_ARGS% ^
    -Pminecraft_version=%~1 ^
    -Pneo_version=%~2 ^
    -Pminecraft_version_range="%~3" ^
    %GRADLE_EXTRA_ARGS%

  if errorlevel 1 (
    set "IT_ERR=!errorlevel!"
    echo ** %~1 integrationTest failed, error code: !IT_ERR!
    exit /b !IT_ERR!
  )
  echo === DONE %~1 ===
  goto :eof

:resolve-jdk25
  set "JDK25="
  if defined JDK25_HOME if exist "%JDK25_HOME%\bin\java.exe" set "JDK25=%JDK25_HOME%"
  if not defined JDK25 if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" (
    findstr /c:"JAVA_VERSION=""25" "%JAVA_HOME%\release" >nul 2>nul && set "JDK25=%JAVA_HOME%"
  )
  if not defined JDK25 if defined ORIG_JAVA_HOME if exist "%ORIG_JAVA_HOME%\bin\java.exe" (
    findstr /c:"JAVA_VERSION=""25" "%ORIG_JAVA_HOME%\release" >nul 2>nul && set "JDK25=%ORIG_JAVA_HOME%"
  )
  if not defined JDK25 (
    for /d %%D in ("%ProgramFiles%\Java\jdk-25*" "%ProgramFiles%\Eclipse Adoptium\jdk-25*" "%ProgramFiles%\Microsoft\jdk-25*" "%LOCALAPPDATA%\Programs\Eclipse Adoptium\jdk-25*" "%LOCALAPPDATA%\Programs\Microsoft\jdk-25*") do (
      if not defined JDK25 if exist "%%~D\bin\java.exe" set "JDK25=%%~D"
    )
  )
  if not defined JDK25 (
    echo [ERROR] 未找到 JDK 25。请设置环境变量 JDK25_HOME 指向 JDK 25 安装目录后重试。
    exit /b 1
  )
  echo   使用 JDK 25: %JDK25%
  goto :eof

:load-env
  if not exist ".env" goto :eof
  for /f "usebackq eol=# tokens=1,* delims==" %%A in (".env") do (
    if not "%%A"=="" if not defined %%A set "%%A=%%~B"
  )
  goto :eof
