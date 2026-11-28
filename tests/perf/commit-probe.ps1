# Shared with the PowerShell 5.1 compile/configuration checks. No Docker calls here.
function Compile-CommitProbe([string]$Root, [string]$EvidenceDirectory) {
    $classes=Join-Path $EvidenceDirectory 'probe'
    New-Item -ItemType Directory -Force $classes | Out-Null
    $source=Join-Path $Root 'tests/perf/CommitCapacityProbe.java'
    Copy-Item -LiteralPath $source -Destination (Join-Path $EvidenceDirectory 'CommitCapacityProbe.java')
    Checked (Join-Path $env:JAVA_HOME 'bin/javac.exe') @('-encoding','UTF-8','-source','8','-target','8','-d',$classes,$source) (Join-Path $EvidenceDirectory 'probe-compile.log')
    Checked (Join-Path $env:JAVA_HOME 'bin/java.exe') @('-Xmx128m',"-Dloader.path=$classes",'-Dloader.main=com.stayora.perf.CommitCapacityProbe',
        '-cp',(Join-Path $Root 'hotel-service/target/app.jar'),'org.springframework.boot.loader.PropertiesLauncher','--check-classpath') (Join-Path $EvidenceDirectory 'classpath-check.log')
    return $classes
}

function New-CommitProbeCompose([string]$Root,[string]$Classes,[int]$Seconds) {
    @{
        services=@{
            mysql=@{
                image='mysql:8.0.44'; mem_limit='1g'
                environment=@('MYSQL_ROOT_PASSWORD','STAYORA_DB_PASSWORD')
                command=@('--default-time-zone=+00:00','--innodb-buffer-pool-size=256M','--innodb-flush-log-at-trx-commit=1',
                    '--sync-binlog=1','--binlog-group-commit-sync-delay=0','--binlog-group-commit-sync-no-delay-count=0')
                volumes=@('mysql-data:/var/lib/mysql',"$((Join-Path $Root 'infra/mysql/01-stayora.sh') -replace '\\','/'):/docker-entrypoint-initdb.d/01-stayora.sh:ro")
                healthcheck=@{test=@('CMD-SHELL','MYSQL_PWD="$$STAYORA_DB_PASSWORD" mysql -h 127.0.0.1 -u hotel_db hotel_db -e "SELECT 1" >/dev/null');interval='3s';timeout='4s';retries=30;start_period='15s'}
            }
            'commit-probe'=@{
                build=@{context=($Root -replace '\\','/');dockerfile='hotel-service/Dockerfile'}
                environment=@('STAYORA_DB_PASSWORD'); mem_limit='320m'
                volumes=@("$($Classes -replace '\\','/'):/probe:ro")
                entrypoint=@('java','-Xms32m','-Xmx128m','-Dloader.path=/probe','-Dloader.main=com.stayora.perf.CommitCapacityProbe',
                    '-cp','/app/app.jar','org.springframework.boot.loader.PropertiesLauncher')
                command=@("$Seconds")
            }
        }
        volumes=@{'mysql-data'=@{}}
    }
}
