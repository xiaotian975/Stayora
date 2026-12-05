"""Exercise the actual Windows PowerShell hash helper without the optional module command."""
import hashlib,json,os,subprocess,tempfile,unittest
from pathlib import Path

ROOT=Path(__file__).resolve().parents[2]

@unittest.skipUnless(os.name=='nt','Windows PowerShell regression')
class FileHashTest(unittest.TestCase):
    def run_hash(self,path,algorithm):
        quote=lambda value:"'"+str(value).replace("'","''")+"'"
        script=("$ErrorActionPreference='Stop'; [Console]::OutputEncoding=[Text.UTF8Encoding]::new($false); "
                +'. '+quote(ROOT/'scripts/file-hash.ps1')+'; Remove-Item Function:Get-FileHash -ErrorAction SilentlyContinue; '
                +'& { & { Get-StayoraFileHash -LiteralPath '+quote(path)+' -Algorithm '+algorithm+' } } | ConvertTo-Json -Compress')
        return subprocess.run(['powershell.exe','-NoProfile','-NonInteractive','-Command',script],capture_output=True,encoding='utf-8',timeout=15)
    def test_both_algorithms_match_python_for_unicode_path_and_binary_data(self):
        with tempfile.TemporaryDirectory() as folder:
            path=Path(folder)/'真实快照 with spaces.bin';payload=bytes(range(256))*7
            path.write_bytes(payload)
            for algorithm in ('SHA256','SHA512'):
                with self.subTest(algorithm=algorithm):
                    result=self.run_hash(path,algorithm)
                    self.assertEqual(result.returncode,0,result.stderr)
                    self.assertEqual(json.loads(result.stdout)['Hash'],hashlib.new(algorithm.lower(),payload).hexdigest().upper())
    def test_missing_snapshot_is_an_error_instead_of_an_empty_accepted_hash(self):
        with tempfile.TemporaryDirectory() as folder:
            self.assertNotEqual(self.run_hash(Path(folder)/'missing.jsonl','SHA256').returncode,0)

if __name__=='__main__':unittest.main()
