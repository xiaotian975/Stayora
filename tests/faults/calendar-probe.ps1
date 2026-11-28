# Shared by the runner and the local compile/configuration check. Does not start Docker.
function Compile-CalendarProbe([string]$Root, [string]$EvidenceDirectory) {
    $classes = Join-Path $EvidenceDirectory 'probe'
    $libs = Join-Path $EvidenceDirectory 'lib'
    New-Item -ItemType Directory -Force -Path $classes,$libs | Out-Null
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $archive = [IO.Compression.ZipFile]::OpenRead((Join-Path $Root 'hotel-service/target/app.jar'))
    try {
        foreach ($entry in $archive.Entries) {
            if ($entry.FullName -like 'BOOT-INF/lib/*.jar') {
                [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $libs ([IO.Path]::GetFileName($entry.FullName))), $true)
            }
        }
    } finally { $archive.Dispose() }
    $source = Join-Path $Root 'tests/faults/CalendarLockProbe.java'
    Copy-Item -LiteralPath $source -Destination (Join-Path $EvidenceDirectory 'CalendarLockProbe.java')
    $classPath = "$(Join-Path $Root 'hotel-service/target/classes');$(Join-Path $Root 'stayora-common/target/classes');$libs/*"
    Checked (Join-Path $env:JAVA_HOME 'bin/javac.exe') @('-encoding','UTF-8','-source','8','-target','8','-cp',$classPath,'-d',$classes,$source) (Join-Path $EvidenceDirectory 'probe-compile.log')
    '<configuration><appender name="CONSOLE" class="ch.qos.logback.core.ConsoleAppender"><encoder><pattern>%level %logger - %msg%n</pattern></encoder></appender><root level="WARN"><appender-ref ref="CONSOLE"/></root></configuration>' |
        Set-Content (Join-Path $classes 'calendar-probe-logback.xml') -Encoding UTF8
    Checked (Join-Path $env:JAVA_HOME 'bin/java.exe') @('-Dlogback.configurationFile=calendar-probe-logback.xml', "-Dloader.path=$classes", '-Dloader.main=com.stayora.hotel.CalendarLockProbe', '-cp', (Join-Path $Root 'hotel-service/target/app.jar'), 'org.springframework.boot.loader.PropertiesLauncher', '--check-classpath') (Join-Path $EvidenceDirectory 'packaged-classpath-check.log')
    return $classes
}

function New-CalendarProbeCompose([string]$Root, [string]$Classes, [int]$Rounds) {
    @{
        services = @{
            mysql = @{
                image = 'mysql:8.0.44'
                environment = @('MYSQL_ROOT_PASSWORD','STAYORA_DB_PASSWORD')
                command = @('--default-time-zone=+00:00','--innodb-buffer-pool-size=128M')
                mem_limit = '768m'
                volumes = @('mysql-data:/var/lib/mysql',"$((Join-Path $Root 'infra/mysql/01-stayora.sh') -replace '\\','/'):/docker-entrypoint-initdb.d/01-stayora.sh:ro")
                healthcheck = @{
                    test = @('CMD-SHELL','MYSQL_PWD="$$STAYORA_DB_PASSWORD" mysql -h 127.0.0.1 -u hotel_db hotel_db -e "SELECT 1" >/dev/null')
                    interval = '3s'; timeout = '4s'; retries = 30; start_period = '15s'
                }
            }
            'calendar-probe' = @{
                build = @{ context = ($Root -replace '\\','/'); dockerfile = 'hotel-service/Dockerfile' }
                environment = @('STAYORA_DB_PASSWORD')
                mem_limit = '320m'
                volumes = @("$($Classes -replace '\\','/'):/probe:ro")
                entrypoint = @('java','-Xms32m','-Xmx192m','-Dlogback.configurationFile=calendar-probe-logback.xml','-Dloader.path=/probe','-Dloader.main=com.stayora.hotel.CalendarLockProbe','-cp','/app/app.jar','org.springframework.boot.loader.PropertiesLauncher')
                command = @("$Rounds")
            }
        }
        volumes = @{ 'mysql-data' = @{} }
    }
}
