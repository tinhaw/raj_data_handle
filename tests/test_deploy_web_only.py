from __future__ import annotations

import json
import os
import subprocess
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]


@pytest.mark.parametrize("failure", ["", "up", "build"])
def test_web_only_rollout_keeps_backends_running_and_restores_failed_image(
    tmp_path: Path, failure: str
) -> None:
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
        "RAJ_SECRET_KEY=fixture-only\n"
        "RAJ_CREDENTIAL_ENCRYPTION_KEY=fixture-only\n"
        "RAJ_CORS_ORIGINS=[]\n"
        "RAJ_SESSION_COOKIE_SECURE=true\n"
    )
    command_log = tmp_path / "docker-calls.jsonl"
    docker = tmp_path / "docker"
    docker.write_text(
        f"#!{sys.executable}\n"
        "import json, os, sys\n"
        "from pathlib import Path\n"
        "args = sys.argv[1:]\n"
        "log = Path(os.environ['RAJ_DEPLOY_TEST_LOG'])\n"
        "prior = log.read_text().splitlines() if log.exists() else []\n"
        "with log.open('a') as stream: stream.write(json.dumps(args) + '\\n')\n"
        "if args[0] == 'inspect':\n"
        "    image = ('sha256:previous' if args[2] == '{{.Image}}'\n"
        "             else 'raj-data-handle-web:latest')\n"
        "    print(image)\n"
        "elif args[0] == 'compose':\n"
        "    if args[-3:] == ['ps', '-q', 'web']: print('web-container')\n"
        "    if os.environ['RAJ_DEPLOY_TEST_FAILURE'] == 'build' and 'build' in args: sys.exit(1)\n"
        "    if os.environ['RAJ_DEPLOY_TEST_FAILURE'] == 'up' and 'up' in args:\n"
        "        if not any('up' in json.loads(line) for line in prior): sys.exit(1)\n"
    )
    docker.chmod(0o755)
    result = subprocess.run(
        ["bash", str(script), "--skip-git", "--web-only"],
        env={
            **os.environ,
            "PATH": f"{tmp_path}:{os.environ['PATH']}",
            "RAJ_DEPLOY_TEST_LOG": str(command_log),
            "RAJ_DEPLOY_TEST_FAILURE": failure,
        },
        capture_output=True,
        text=True,
        check=False,
    )
    commands = [json.loads(line) for line in command_log.read_text().splitlines()]
    builds = [args for args in commands if "build" in args]
    assert len(builds) == 1
    assert builds[0][-2:] == ["build", "web"]
    rollouts = [args for args in commands if "up" in args]
    assert len(rollouts) == {"": 1, "up": 2, "build": 0}[failure]
    for args in rollouts:
        assert args[-1] == "web"
        assert "--no-deps" in args
        assert "--wait" in args
        assert "--remove-orphans" not in args
    tags = [args for args in commands if args[:2] == ["image", "tag"]]
    assert tags[0][2] == "sha256:previous"
    assert tags[0][3].startswith("raj-data-handle-web:rollback-")
    if failure == "up":
        assert tags[-1] == ["image", "tag", "sha256:previous", "raj-data-handle-web:latest"]
        assert "previous Web image was restored" in result.stderr
    assert result.returncode == (1 if failure else 0)


@pytest.mark.parametrize("conflict", ["--init", "--schema-only"])
def test_web_only_rejects_initialization_and_migration_before_access(conflict: str) -> None:
    result = subprocess.run(
        ["bash", str(ROOT / "deploy/deploy-rajluck.sh"), "--web-only", conflict],
        capture_output=True,
        text=True,
        check=False,
    )
    assert result.returncode == 1
    assert "--web-only cannot be combined" in result.stderr
