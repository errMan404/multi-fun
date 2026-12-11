"""Run the actual directory migration against copied, unrelated and missing data."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

from build_env import BuildEnvironment


class GameDataPathsTests(unittest.TestCase):
    def test_copied_spaces_use_their_own_engine_directory(self):
        validation = Path(__file__).resolve().parent
        environment = BuildEnvironment()
        with tempfile.TemporaryDirectory(prefix="space-path-test-") as directory:
            target = Path(directory)
            helper = validation / "engine-diagnostics/src/com/example/myapp/enginediag/GameDataPaths.java"
            device_id = validation / "engine-diagnostics/src/com/example/myapp/enginediag/SpaceDeviceId.java"
            copy_files = validation / "engine-diagnostics/src/com/example/myapp/enginediag/SpaceCopyFiles.java"
            clone_mgr = validation / "engine-diagnostics/src/com/example/myapp/enginediag/SpaceCloneManager.java"
            res_sync = validation / "engine-diagnostics/src/com/example/myapp/enginediag/SpaceResourceSync.java"
            launcher = validation / "engine-diagnostics/src/com/example/myapp/enginediag/GameSpaceLauncher.java"
            task_resume = validation / "engine-diagnostics/src/com/example/myapp/enginediag/SpaceTaskResume.java"
            keep_alive_slot = validation / "engine-diagnostics/src/com/example/myapp/enginediag/SpaceKeepAliveSlot.java"
            keep_alive_svc = validation / "engine-diagnostics/src/com/example/myapp/enginediag/SpaceKeepAliveService.java"
            harness = validation / "tests/GameDataPathsRegression.java"
            environment.run(environment.jdk / "bin/javac", "--release", "8", "-encoding", "UTF-8",
                "-cp", environment.android_jar, "-d", target,
                helper, device_id, copy_files, clone_mgr, res_sync, launcher, task_resume,
                keep_alive_slot, keep_alive_svc, harness)
            result = subprocess.run(environment.command(environment.jdk / "bin/java", "-cp",
                str(target) + os.pathsep + str(environment.android_jar),
                "com.example.myapp.enginediag.GameDataPathsRegression", str(target / "users")),
                capture_output=True, text=True, env=environment.env)
            self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
            self.assertIn("directory isolation regression passed", result.stdout)


if __name__ == "__main__":
    unittest.main()
