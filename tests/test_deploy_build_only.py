import json
import os
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]


@pytest.mark.parametrize("failure", ["", "erp-compat"])
def test_build_only_prepares_images_without_schema_or_service_mutations(tmp_path, failure):
    script = tmp_path / "deploy.sh"
    script.write_text(
        (ROOT / "deploy/deploy-rajluck.sh")
        .read_text()
        .replace("/opt/raj_data_handle", str(tmp_path))
    )
    (tmp_path / "deploy").mkdir()
    (tmp_path / "deploy/compose.rajluck.yml").write_text("services: {}\n")
    (tmp_path / ".env").write_text(
        "RAJ_DATABASE_URL=postgresql://fixture:fixture@rds.example.test/data_handle\n"
        "RAJ_SECRET_KEY=fixture-only\nRAJ_CREDENTIAL_ENCRYPTION_KEY=fixture-only\n"
        "RAJ_CORS_ORIGINS=[]\nRAJ_SESSION_COOKIE_SECURE=true\n"
    )
    log = tmp_path / "calls.jsonl"
    docker = tmp_path / "docker"
    docker.write_text(
        f"#!{sys.executable}\n"
        "import json,os,sys\nfrom pathlib import Path\n"
        "args=sys.argv[1:]\n"
        "with Path(os.environ['RAJ_BUILD_TEST_LOG']).open('a') as f: "
        "f.write(json.dumps(args)+'\\n')\n"
        "if args[-1]==os.environ['RAJ_BUILD_TEST_FAIL']:sys.exit(1)\n"
    )
    docker.chmod(0o755)
    result = subprocess.run(
        ["bash", str(script), "--skip-git", "--build-only"],
        env={
            **os.environ,
            "PATH": f"{tmp_path}:{os.environ['PATH']}",
            "RAJ_BUILD_TEST_LOG": str(log),
            "RAJ_BUILD_TEST_FAIL": failure,
        },
        capture_output=True,
        text=True,
    )
    calls = [json.loads(line) for line in log.read_text().splitlines()]
    assert all("build" in args and "up" not in args and "run" not in args for args in calls)
    assert [args[-1] for args in calls] == (
        ["api", "worker", "erp-compat"] if failure else ["api", "worker", "erp-compat", "web"]
    )
    assert result.returncode == (1 if failure else 0)


@pytest.mark.parametrize("conflict", ["--schema-only", "--init", "--web-only"])
def test_build_only_rejects_actions_that_mutate_production(conflict):
    result = subprocess.run(
        ["bash", str(ROOT / "deploy/deploy-rajluck.sh"), "--build-only", conflict],
        capture_output=True,
        text=True,
    )
    assert result.returncode == 1
    assert "--build-only cannot be combined" in result.stderr
