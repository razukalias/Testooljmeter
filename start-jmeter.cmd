@echo off
rem Starts JMeter with TsRunner.jmx on a Java that JMeter 5.6.3 can use (Java 8 up to 21).
rem Use this when the Java installed on the machine is too new (22 or later). Nothing on the machine is changed:
rem JAVA_HOME is only set for this window.
rem
rem Edit the two lines below once:
rem   JAVA_HOME   = a folder that contains bin\java.exe (an unpacked JDK .zip is enough)
rem   JMETER_HOME = the Apache JMeter folder (it contains bin\jmeter.bat)
set "JAVA_HOME=C:\java\jdk8"
set "JMETER_HOME=C:\Users\Razzouk\OneDrive\Desktop\jemeter\apache-jmeter-5.6.3"

set "PATH=%JAVA_HOME%\bin;%PATH%"
rem If an https site gives "PKIX path building failed" (a certificate Java does not trust, e.g. a company CA), remove the word rem from the next line:
rem set "JVM_ARGS=-Djavax.net.ssl.trustStore=NONE -Djavax.net.ssl.trustStoreType=Windows-ROOT"
echo JAVA_HOME   = %JAVA_HOME%
echo JMETER_HOME = %JMETER_HOME%
echo This script folder = %~dp0
echo.
echo Java used:
"%JAVA_HOME%\bin\java.exe" -version
echo.
cd /d "%JMETER_HOME%\bin"
call jmeter.bat -j "%~dp0jmeter.log" -t "%~dp0TsRunner.jmx"
echo.
echo JMeter has ended.
pause
