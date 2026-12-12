@echo off
setlocal enabledelayedexpansion
set "SCRIPT_PATH=%~f0"
cd /d "%~dp0"
chcp 65001 >nul

call :load-env
set "ORIG_JAVA_HOME=%JAVA_HOME%"

set "ONLY="
set "JOBS=1"
set "EXTRA_ARGS="

:parse_args
if "%~1"=="" goto :args_done
set "ARG=%~1"
  if "!ARG!"=="--" (
    shift
    goto :collect_extra
  )
  if /i "!ARG!"=="-h" goto :usage
  if /i "!ARG!"=="--help" goto :usage
  if "!ARG!"=="-j" (
    if "%~2"=="" (
      echo [ERROR] -j 需要一个正整数参数
      exit /b 1
    )
    set "JOBS=%~2"
    shift
    shift
    goto :parse_args
  )
  if /i "!ARG!"=="--jobs" (
    if "%~2"=="" (
      echo [ERROR] --jobs 需要一个正整数参数
      exit /b 1
    )
    set "JOBS=%~2"
    shift
    shift
    goto :parse_args
  )
  if /i "!ARG:~0,7!"=="--jobs=" (
    set "JOBS=!ARG:~7!"
    shift
    goto :parse_args
  )
  if "!ARG:~0,2!"=="-j" (
    set "JOBS=!ARG:~2!"
    shift
    goto :parse_args
  )
  if /i "!ARG!"=="--parallel" (
    set "NEXT_ARG=%~2"
    if defined NEXT_ARG (
      call :is-pos-int "!NEXT_ARG!"
      if "!IS_POS_INT!"=="1" (
        set "JOBS=!NEXT_ARG!"
        shift
        shift
        goto :parse_args
      )
    )
    set "JOBS=2"
    shift
    goto :parse_args
  )
  if /i "!ARG:~0,11!"=="--parallel=" (
    set "JOBS=!ARG:~11!"
    shift
    goto :parse_args
  )
  if /i "!ARG!"=="--tests" (
    if not "%~2"=="" (
      set "EXTRA_ARGS=!EXTRA_ARGS! %1 %2"
      shift
      shift
      goto :parse_args
    )
  )
  if "!ARG!"=="-x" (
    if not "%~2"=="" (
      set "EXTRA_ARGS=!EXTRA_ARGS! %1 %2"
      shift
      shift
      goto :parse_args
    )
  )
  if /i "!ARG!"=="--exclude-task" (
    if not "%~2"=="" (
      set "EXTRA_ARGS=!EXTRA_ARGS! %1 %2"
      shift
      shift
      goto :parse_args
    )
  )
  if not defined ONLY if defined ARG if not "!ARG:~0,1!"=="-" (
    set "ONLY=%~1"
    shift
    goto :parse_args
  )
  set "EXTRA_ARGS=!EXTRA_ARGS! %1"
  shift
  goto :parse_args

:collect_extra
if "%~1"=="" goto :args_done
set "EXTRA_ARGS=!EXTRA_ARGS! %1"
shift
goto :collect_extra

:args_done
call :is-pos-int "%JOBS%"
if not "%IS_POS_INT%"=="1" (
  echo [ERROR] 并发数必须为正整数，当前值: %JOBS%
  exit /b 1
)

if defined ONLY goto :run_serial
if %JOBS% GTR 1 goto :run_parallel

:run_serial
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

:run_parallel
set "VERSIONS="
for /f "usebackq eol=# tokens=1-5 delims=|" %%a in ("%~dp0version-matrix.txt") do (
  if defined VERSIONS (
    set "VERSIONS=!VERSIONS!,%%a"
  ) else (
    set "VERSIONS=%%a"
  )
)
if not defined VERSIONS (
  echo [ERROR] version-matrix.txt 未包含任何 MC 版本
  exit /b 1
)

set "RUN_IT_SCRIPT=%SCRIPT_PATH%"
set "RUN_IT_VERSIONS=%VERSIONS%"
set "RUN_IT_EXTRA_ARGS=%EXTRA_ARGS%"
set "RUN_IT_JOBS=%JOBS%"

powershell -NoProfile -ExecutionPolicy Bypass -Command "$ErrorActionPreference='Stop'; $q=[char]34; $scriptPath=$env:RUN_IT_SCRIPT; $versions=$env:RUN_IT_VERSIONS -split ',' | Where-Object { $_ -ne '' }; $extra=$env:RUN_IT_EXTRA_ARGS; $maxJobs=[Math]::Min([int]$env:RUN_IT_JOBS, $versions.Count); if ($maxJobs -gt 1) { $sources=' ' + (@($extra, $env:GRADLE_EXTRA_ARGS, $env:GRADLE_OPTS, $env:JAVA_TOOL_OPTIONS) -join ' '); foreach ($m in [regex]::Matches($sources, '(?i)(?:\s|\x22)-Dfoldbackup\.(?:serverPort|rconPort)(?:=([^\s\x22]*))?')) { $v=$m.Groups[1].Value; if ($v -ne '0') { [Console]::Error.WriteLine('[ERROR] 并发模式 (-j ' + $maxJobs + ') 禁止固定 foldbackup.serverPort / foldbackup.rconPort，请移除该参数或改用串行执行。'); exit 1 } } }; $allSw=[System.Diagnostics.Stopwatch]::StartNew(); $procNote=if ($env:FOLDBACKUP_SERVER_ACTIVE_PROCESSORS) { ', ActiveProcessorCount=' + $env:FOLDBACKUP_SERVER_ACTIVE_PROCESSORS } else { '' }; Write-Host ('=== 并发执行 integrationTest (并发度: ' + $maxJobs + $procNote + ', 版本: ' + ($versions -join ', ') + ') ==='); $queue=[System.Collections.Generic.Queue[string]]::new([string[]]$versions); $running=[System.Collections.Generic.List[object]]::new(); $results=[System.Collections.Generic.List[object]]::new(); try { while ($queue.Count -gt 0 -or $running.Count -gt 0) { while ($queue.Count -gt 0 -and $running.Count -lt $maxJobs) { $ver=$queue.Dequeue(); $mcDir=Join-Path (Get-Location) ('build\mc-' + $ver); [void](New-Item -ItemType Directory -Force -Path $mcDir); $log=Join-Path $mcDir 'matrix-it.log'; $inner=$q + $scriptPath + $q + ' ' + $ver + $(if ($extra) { ' ' + $extra } else { '' }); $cmdArgs='/d /c ' + $q + $inner + ' > ' + $q + $log + $q + ' 2>&1' + $q; $psi=[System.Diagnostics.ProcessStartInfo]::new('cmd.exe', $cmdArgs); $psi.UseShellExecute=$false; $psi.WorkingDirectory=(Get-Location).Path; $sw=[System.Diagnostics.Stopwatch]::StartNew(); $proc=[System.Diagnostics.Process]::Start($psi); Write-Host ('[START] MC ' + $ver + ' (pid=' + $proc.Id + ', log=build/mc-' + $ver + '/matrix-it.log)'); $running.Add([PSCustomObject]@{ Version=$ver; Process=$proc; Watch=$sw; Log=$log }) }; Start-Sleep -Milliseconds 250; for ($i=$running.Count-1; $i -ge 0; $i--) { $it=$running[$i]; if ($it.Process.HasExited) { $it.Watch.Stop(); $code=$it.Process.ExitCode; $sec=[Math]::Round($it.Watch.Elapsed.TotalSeconds, 2); if ($code -eq 0) { Write-Host ('[PASS]  MC ' + $it.Version + ' (' + $sec + 's)') } else { Write-Host ('[FAIL]  MC ' + $it.Version + ' exit=' + $code + ' (' + $sec + 's)') }; $results.Add([PSCustomObject]@{ Version=$it.Version; ExitCode=$code; Seconds=$sec; Log=$it.Log }); $it.Process.Dispose(); $running.RemoveAt($i) } } } } finally { foreach ($it in $running) { try { if (-not $it.Process.HasExited) { & taskkill /PID $it.Process.Id /T /F 2>$null | Out-Null } } finally { $it.Process.Dispose() } } }; $allSw.Stop(); Write-Host ('=== 并发执行汇总 (实际耗时: ' + [Math]::Round($allSw.Elapsed.TotalSeconds, 2) + 's) ==='); foreach ($r in $results) { $st=if ($r.ExitCode -eq 0) { 'PASS' } else { 'FAIL(' + $r.ExitCode + ')' }; Write-Host ('  ' + $r.Version + ' : ' + $st + ' - ' + $r.Seconds + 's (log: build/mc-' + $r.Version + '/matrix-it.log)') }; $failed=$results | Where-Object { $_.ExitCode -ne 0 }; if ($failed) { foreach ($f in $failed) { Write-Host ('--- ' + $f.Version + ' 失败日志末尾 40 行 (' + $f.Log + ') ---'); if (Test-Path $f.Log) { Get-Content -Path $f.Log -Encoding UTF8 -Tail 40 | ForEach-Object { Write-Host $_ } } }; exit 1 }"
exit /b %errorlevel%

:usage
echo 用法:
echo   matrix-it.bat [MC_VERSION] [选项] [Gradle 参数...]   (以上部分可任意顺序混排)
echo.
echo 选项:
echo   -j N, --jobs N       并发执行 version-matrix.txt 中的多个 MC 版本（区分大小写，默认 1）
echo   --parallel [N]       等同于 --jobs N（省略 N 时默认 2）
echo   --                   停止解析脚本选项，剩余参数原样透传给 Gradle
echo   -h, --help           显示此帮助信息
echo.
echo 说明:
echo   - Windows cmd.exe 会将未加引号的 = 拆分为两个参数，含 = 的透传参数必须用双引号包裹，
echo     例如 "-Dfoldbackup.serverXmx=2G"、"-Dfoldbackup.serverActiveProcessors=4"、"-Pfoo=bar"。
echo   - 可选通过 FOLDBACKUP_SERVER_ACTIVE_PROCESSORS 或 "-Dfoldbackup.serverActiveProcessors=N"
echo     限制单服务端线程数；并发模式 (-j N) 禁止固定端口参数。
echo.
echo 示例:
echo   matrix-it.bat                      串行运行全部版本（保留按版本隔离的增量缓存）
echo   matrix-it.bat 1.21.11              仅运行 1.21.11
echo   matrix-it.bat --tests "*Poi*" 1.21.1
echo   matrix-it.bat 1.21.1 "-Dfoldbackup.serverXmx=2G" --tests "*Poi*"
echo   matrix-it.bat -j 2                 以 2 并发跑完所有版本
exit /b 0

:is-pos-int
set "IS_POS_INT=0"
set "TEST_NUM=%~1"
if not defined TEST_NUM goto :eof
if "!TEST_NUM:~0,1!"=="0" goto :eof
if not "!TEST_NUM:~9!"=="" goto :eof
for /f "delims=0123456789" %%x in ("!TEST_NUM!") do goto :eof
set "IS_POS_INT=1"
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

  set "MC_BUILD_DIR=build\mc-%~1"
  set "MC_CACHE_DIR=.gradle\project-cache\mc-%~1"
  if exist "%MC_BUILD_DIR%\reports\integrationTest\%~1" rmdir /s /q "%MC_BUILD_DIR%\reports\integrationTest\%~1"
  if exist "%MC_BUILD_DIR%\test-results\integrationTest\%~1" rmdir /s /q "%MC_BUILD_DIR%\test-results\integrationTest\%~1"

  call gradlew.bat integrationTest --no-configuration-cache ^
    --project-cache-dir "%MC_CACHE_DIR%" ^
    -PversionedBuildDir=true ^
    %EXTRA_ARGS% ^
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
