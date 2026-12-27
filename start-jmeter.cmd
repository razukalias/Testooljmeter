@echo off
rem Starts JMeter with TsRunner.jmx on a Java that JMeter 5.6.3 can use (Java 8 up to 21).
rem Use this when the Java installed on the machine is too new (22 or later) or too old.
rem Nothing is installed or changed on the machine: JAVA_HOME is only set for this window.
rem
rem Edit the two lines below once:
rem   JAVA_HOME   = a folder with a JDK 8 to 21 (a downloaded .zip, unpacked anywhere, is enough)
rem   JMETER_HOME = the Apache JMeter folder
set "JAVA_HOME=C:\Java\jdk-21"
set "JMETER_HOME=C:\Program Files (x86)\Apache\Apache Jmeter 5.6.3"

if not exist "%JAVA_HOME%\bin\java.exe" (
  echo Java was not found in "%JAVA_HOME%".
  echo Edit JAVA_HOME at the top of this file so it points to the folder that contains bin\java.exe.
  pause
  exit /b 1
)
if not exist "%JMETER_HOME%\bin\jmeter.bat" (
  echo JMeter was not found in "%JMETER_HOME%".
  echo Edit JMETER_HOME at the top of this file.
  pause
  exit /b 1
)
set "PATH=%JAVA_HOME%\bin;%PATH%"
echo Using this Java:
java -version
start "" "%JMETER_HOME%\bin\jmeter.bat" -t "%~dp0TsRunner.jmx"
