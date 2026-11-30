@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0"
chcp 65001 >nul

call :load-env
set "ORIG_JAVA_HOME=%JAVA_HOME%"

set "ONLY="
set "EXTRA_ARGS="
set "HAS_TESTS_FILTER=0"
set "HAS_RERUN=0"
set "RAN_CORE_TEST=0"

:parse_args
if "%~1"=="" goto :args_done
set "ARG=%~1"
  if /i "%ARG%"=="--" (
    shift
    goto :collect_extra
  )
  if /i "%ARG%"=="-h" goto :usage
  if /i "%ARG%"=="--help" goto :usage
  if not defined ONLY if not "!ARG:~0,1!"=="-" (
    set "ONLY=%~1"
    shift
    goto :parse_args
  )
  goto :collect_extra

:collect_extra
if "%~1"=="" goto :args_done
set "EXTRA_ARG=%~1"
if /i "!EXTRA_ARG!"=="--tests" set "HAS_TESTS_FILTER=1"
if /i "!EXTRA_ARG:~0,8!"=="--tests=" set "HAS_TESTS_FILTER=1"
if /i "!EXTRA_ARG!"=="--rerun" set "HAS_RERUN=1"
set "EXTRA_ARGS=!EXTRA_ARGS! %1"
shift
goto :collect_extra

:args_done
set "MATCHED=0"
set "RAN_COUNT=0"
set "EXIT_CODE=0"

for /f "usebackq eol=# tokens=1-5 delims=|" %%a in ("%~dp0version-matrix.txt") do (
  call :run_version %%a %%b "%%c" %%d
  if errorlevel 1 (
    set "EXIT_CODE=!errorlevel!"
    goto :abort
  )
)

if defined ONLY if "!MATCHED!"=="0" (
  echo [ERROR] 未在 version-matrix.txt 中找到版本: %ONLY%
  exit /b 1
)
if "!RAN_COUNT!"=="0" (
  echo [ERROR] version-matrix.txt 未包含任何 MC 版本
  exit /b 1
)

if "!RAN_CORE_TEST!"=="1" (
  echo === 全部版本单元测试通过（共 !RAN_COUNT! 个版本，含 1 次 coreTest）===
) else (
  echo === 全部版本测试通过（共 !RAN_COUNT! 个版本）===
)
goto :eof

:abort
exit /b !EXIT_CODE!

:usage
echo 用法:
echo   matrix-test.bat [MC_VERSION] [--] [Gradle 参数...]
echo.
echo 说明:
echo   默认在首个执行版本顺带运行一次 coreTest（纯 JVM 单测），再逐个运行各版本 test
echo   （1.21.1 为全量 mod.* + compatTest，其余版本为 compatTest）。
echo   传入 --tests 过滤用例时会自动跳过 coreTest，仅过滤 test（纯 JVM 单测请用 gradlew coreTest --tests）。
echo.
echo 示例:
echo   matrix-test.bat                         运行全部单元测试（1 次 coreTest + 全部版本 test）
echo   matrix-test.bat 1.21.11                 仅运行 1.21.11（含 1 次 coreTest）
echo   matrix-test.bat 26.2 --tests "*CommandCompat*"
echo   matrix-test.bat --rerun                 强制全部版本重新执行单元测试
echo   matrix-test.bat -h                      显示此帮助信息
exit /b 0

:run_version
  if defined ONLY if not "%ONLY%"=="%~1" goto :eof
  set "MATCHED=1"

  if "%~4"=="25" (
    call :resolve-jdk25
    if errorlevel 1 exit /b !errorlevel!
    set "JAVA_HOME=!JDK25!"
  ) else (
    if defined JDK21_HOME (set "JAVA_HOME=%JDK21_HOME%") else (set "JAVA_HOME=%ORIG_JAVA_HOME%")
  )

  set "RUN_CORE=0"
  if "!HAS_TESTS_FILTER!"=="0" if "!RAN_CORE_TEST!"=="0" set "RUN_CORE=1"

  if "!RUN_CORE!"=="1" (
    if "!HAS_RERUN!"=="1" (
      set "GRADLE_TASKS=coreTest --rerun test"
    ) else (
      set "GRADLE_TASKS=coreTest test"
    )
    echo === coreTest + test for MC %~1 / NeoForge %~2 ===
  ) else (
    set "GRADLE_TASKS=test"
    echo === test for MC %~1 / NeoForge %~2 ===
  )

  set "MC_CACHE_DIR=.gradle\project-cache\mc-%~1"

  call gradlew.bat !GRADLE_TASKS! --no-configuration-cache ^
    --project-cache-dir "%MC_CACHE_DIR%" ^
    -PversionedBuildDir=true ^
    %EXTRA_ARGS% ^
    -Pminecraft_version=%~1 ^
    -Pneo_version=%~2 ^
    -Pminecraft_version_range="%~3" ^
    %GRADLE_EXTRA_ARGS%

  if errorlevel 1 (
    set "TEST_ERR=!errorlevel!"
    echo ** %~1 测试失败（退出码 !TEST_ERR!），中止
    exit /b !TEST_ERR!
  )
  if "!RUN_CORE!"=="1" set "RAN_CORE_TEST=1"
  set /a RAN_COUNT+=1
  echo === 完成 %~1 ===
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
