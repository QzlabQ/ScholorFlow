"""本地入口的保护条件。所有重置测试均使用假 Docker 命令。"""

import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import call, patch

import dev_env
import dev_runtime as runtime


def settings():
    config = dev_env.parse_env_text((dev_env.ROOT / ".env.example").read_text(encoding="utf-8"))
    for name in dev_env.missing_required(config):
        config[name] = "fixture-private-" + name
    return config


class RuntimeTests(unittest.TestCase):
    def setUp(self):
        self.config = settings()

    def test_locked_dependencies_install_in_project_only(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            with patch("subprocess.run") as run, patch("shutil.which", return_value="npm"):
                dev_env.install_dependencies(root)
            venv, pip, npm, maven = run.call_args_list
            self.assertEqual(venv.args[0][-1], root / ".local/venv")
            self.assertEqual(pip.args[0][0], dev_env.project_python(root))
            self.assertIn(root / "scripts/data/requirements.txt", pip.args[0])
            self.assertIn(root / "docs/构件设计/接口设计/requirements.txt", pip.args[0])
            self.assertEqual(npm.kwargs["cwd"], root / "frontend")
            self.assertIn("ci", npm.args[0])
            self.assertIn("--engine-strict", npm.args[0])
            self.assertEqual(maven.kwargs["cwd"], root / "backend")
            self.assertIn("test-compile", maven.args[0])
            for invocation in run.call_args_list:
                self.assertTrue(invocation.kwargs["check"])

    def test_children_get_only_their_local_configuration(self):
        self.config.update(SF_COLLECTION_ENABLED="true", SF_OPENALEX_API_KEY="sample-private")
        # Windows 清空再恢复环境时可能丢失值为空的 Git 变量，只替换测试读取的字典。
        with patch.object(os, "environ", {**os.environ, **self.config}):
            site = runtime.service_env("web", self.config)
            jobs = runtime.service_env("worker", self.config)
            frontend = runtime.service_env("frontend", self.config)
        self.assertFalse(any(k.startswith("SF_") for k in frontend))
        self.assertEqual(jobs["SF_COLLECTION_ENABLED"], "true")
        self.assertNotIn("SF_DB_WEB_PASSWORD", jobs)
        self.assertNotIn("SF_REQUEST_HMAC_KEY", jobs)
        self.assertNotIn("SF_DB_WORKER_PASSWORD", site)
        self.assertNotIn("SF_OPENALEX_API_KEY", site)
        for child in (site, jobs, frontend):
            self.assertNotIn("SF_DB_MIGRATION_PASSWORD", child)

    def test_start_only_seeds_empty_database_and_keeps_worker_setting(self):
        self.config["SF_COLLECTION_ENABLED"] = "true"
        with patch.object(runtime, "psql", side_effect=["t","f"]), \
                patch.object(runtime, "project_python", return_value=Path(__file__)), \
                patch("subprocess.run") as seed, patch.object(runtime, "up") as up, \
                patch.object(runtime, "migrate") as migrate, patch.object(runtime, "start_apps") as start:
            for _ in range(2):
                runtime.manage("start", self.config)
            self.assertEqual(up.call_count, 2)
            self.assertEqual(migrate.call_count, 2)
            self.assertEqual(start.call_count, 2)
            seed.assert_called_once()
            self.assertEqual(seed.call_args.args[0][-1], "development")
            self.assertEqual(seed.call_args.kwargs["env"]["SF_COLLECTION_ENABLED"], "false")
            self.assertEqual(self.config["SF_COLLECTION_ENABLED"], "true")

    def test_missing_values_and_failed_commands_never_print_secrets(self):
        values = dict(self.config, SF_DB_WEB_PASSWORD="")
        with self.assertRaisesRegex(ValueError, "SF_DB_WEB_PASSWORD") as failure:
            runtime.check_local(values)
        self.assertNotIn("fixture-private", str(failure.exception))
        with patch("subprocess.run", return_value=subprocess.CompletedProcess([],1,"private","private")):
            with self.assertRaises(ValueError) as failure:
                runtime.command(["docker", "private"])
            self.assertNotIn("private", str(failure.exception))

    def test_remote_or_unknown_reset_targets_never_reach_compose(self):
        for key, value in {
            "SF_DB_HOST":"cloud.invalid", "SF_DB_NAME":"production", "SF_DB_PORT":"5432",
            "SF_SEARCH_URL":"https://search.invalid", "SF_ENV":"demo", "SF_STORAGE_TYPE":"obs",
            "SF_STORAGE_ROOT":"../storage", "SF_NOTIFICATION_MODE":"external",
            "SPRING_PROFILES_ACTIVE":"demo", "DOCKER_HOST":"ssh://remote.invalid", "PGHOST":"remote",
        }.items():
            with self.subTest(key=key), patch.object(runtime, "command") as command:
                with self.assertRaises(ValueError):
                    runtime.reset(dict(self.config, **{key:value}))
                command.assert_not_called()

    def test_rejects_remote_daemon_and_other_checkout(self):
        with patch.object(runtime, "command", return_value="ssh://remote.invalid"):
            with self.assertRaises(ValueError):
                runtime.check_docker(self.config)
        foreign = [{"Config":{"Labels":{"com.docker.compose.project.config_files":"/other/compose.yaml"}}}]
        with patch.object(runtime, "command", side_effect=["unix:///var/run/docker.sock","123",json.dumps(foreign)]):
            with self.assertRaises(ValueError):
                runtime.check_docker(self.config)

    def test_reset_requires_terminal_exact_confirmation_and_unchanged_volumes(self):
        for tty, answer, after in [(False,"RESET scholarflow-local",1),(True,"yes",1),
                                   (True,"RESET scholarflow-local",2)]:
            with self.subTest(tty=tty, answer=answer), patch.object(runtime,"reset_targets",side_effect=[{"db":1},{"db":after}]), \
                    patch.object(runtime,"load_config",return_value=self.config), \
                    patch("sys.stdin.isatty",return_value=tty), patch("builtins.input",return_value=answer), \
                    patch.object(runtime,"compose") as compose, patch.object(runtime,"stop_service") as stop:
                with self.assertRaises(ValueError):
                    runtime.reset(self.config)
                compose.assert_not_called()
                stop.assert_not_called()

    def test_reset_checks_published_ports_mounts_and_volume_ownership(self):
        volumes = [runtime.PROJECT + "_" + name for name in runtime.VOLUMES]

        def container(name, port, host, names):
            return {
                "Config": {"Labels": {"com.docker.compose.service": name}},
                "HostConfig": {"PortBindings": {port: [{"HostIp": "127.0.0.1", "HostPort": host}]}},
                "Mounts": [{"Type": "volume", "Name": label} for label in names],
            }

        services = [container("postgres", "5432/tcp", "15432", volumes[:2]),
                    container("search", "9200/tcp", "19200", volumes[2:])]
        metadata = [
            {"Name": name, "CreatedAt": "today", "Driver": "local", "Options": None,
             "Labels": {"com.docker.compose.project": runtime.PROJECT,
                        "com.docker.compose.volume": label}}
            for label, name in zip(runtime.VOLUMES, volumes)
        ]

        def verify():
            with patch.object(runtime, "check_docker", return_value=["a", "b"]), \
                    patch.object(runtime, "command", side_effect=[json.dumps(services), json.dumps(metadata)]):
                return runtime.reset_targets(self.config)

        self.assertEqual(set(verify()), set(volumes))
        metadata[0]["Labels"]["com.docker.compose.project"] = "different"
        with self.assertRaises(ValueError):
            verify()
        metadata[0]["Labels"]["com.docker.compose.project"] = runtime.PROJECT
        services[1]["Mounts"][0]["Name"] = "other-search"
        with self.assertRaises(ValueError):
            verify()
        services[1]["Mounts"][0]["Name"] = volumes[-1]
        services[0]["HostConfig"]["PortBindings"]["5432/tcp"][0]["HostIp"] = "0.0.0.0"
        with self.assertRaises(ValueError):
            verify()

    def test_confirmed_reset_and_normal_stop_are_different(self):
        with patch.object(runtime,"reset_targets",return_value={"db":1}), \
                patch.object(runtime,"load_config",return_value=self.config), \
                patch("sys.stdin.isatty",return_value=True), patch("builtins.input",return_value="RESET scholarflow-local"), \
                patch.object(runtime,"compose") as compose, patch.object(runtime,"stop_service"), \
                patch.object(runtime,"check_docker",return_value=["db","search"]), \
                patch.object(runtime,"up") as up, patch.object(runtime,"migrate") as migrate, \
                patch.object(runtime,"seed_if_empty") as seed:
            runtime.manage("stop",self.config)
            compose.assert_called_once_with(self.config,"stop")
            runtime.manage("reset",self.config)
            self.assertEqual(compose.call_args,call(self.config,"down","--volumes"))
            for operation in (up,migrate,seed):
                operation.assert_called_once_with(self.config)

    def test_start_failure_only_stops_new_apps(self):
        with patch.object(runtime,"running",side_effect=lambda name:name=="web"), \
                patch.object(runtime,"launch",side_effect=[None, ValueError("occupied")]), \
                patch.object(runtime,"build"),patch.object(runtime,"stop_service") as stop:
            with self.assertRaises(ValueError):
                runtime.start_apps(runtime.SERVICES)
            stop.assert_called_once_with("worker")

    def test_logs_show_only_known_events_even_if_a_previous_log_contains_raw_output(self):
        with tempfile.TemporaryDirectory() as temp, patch.object(runtime, "LOCAL", Path(temp)):
            path = runtime.log_path("web")
            path.parent.mkdir(parents=True)
            allowed = "2026-12-28T10:00:00 web ready"
            path.write_text(f"{allowed}\n{allowed} private-data\nSF_DB_WEB_PASSWORD=private\n",
                            encoding="utf-8")
            self.assertEqual(list(runtime.recent_events("web")), [allowed])


if __name__ == "__main__":
    unittest.main()
