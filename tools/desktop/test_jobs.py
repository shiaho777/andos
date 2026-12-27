import hashlib
from pathlib import Path
import plistlib
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import firmware
from stage import jobs_from, native_services


class Volume:
    def __init__(self, *programs):
        self.programs = programs

    def lookup(self, path):
        return (1, 8) if Path(path).name in self.programs else None


class DesktopJobsTest(unittest.TestCase):
    def setUp(self):
        directory = TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        for name in ("SpringBoard", "runningboardd", "backboardd", "notifyd", "lsd"):
            self.write(name)

    def write(self, name, **fields):
        label = f"com.apple.{name}"
        (self.root / f"{label}.plist").write_bytes(plistlib.dumps(dict(Label=label, **fields)))

    def jobs(self, *programs):
        return {name[:-6]: plistlib.loads(data) for name, data in jobs_from(self.root, Volume(*programs)).items()}

    def test_springboard_only_hosts_factory_when_serving_notifications(self):
        factory = "com.apple.usernotificationsserver.DefaultDataProviderFactory"
        self.assertNotIn(factory, self.jobs()["com.apple.SpringBoard"].get("MachServices", {}))
        self.write("SpringBoard", MachServices={"com.apple.usernotifications.usernotificationservice": True})
        jobs = self.jobs("calaccessd")
        self.assertTrue(jobs["com.apple.SpringBoard"]["MachServices"][factory])
        services = jobs["com.apple.calaccessd"]["MachServices"]
        self.assertTrue(services["com.apple.calaccessd.xpc"])
        self.assertTrue(services["com.apple.usernotifications.delegate.com.apple.mobilecal"])

    def test_telephony_restart_guard_depends_on_staged_services(self):
        flag = "HAKIOS_NO_COMMCENTER"
        self.assertEqual([label for label, job in self.jobs().items()
                          if job.get("EnvironmentVariables", {}).get(flag) == "1"], ["com.apple.SpringBoard"])
        self.write("SpringBoard", EnvironmentVariables={flag: "0"})
        self.assertEqual(self.jobs()["com.apple.SpringBoard"]["EnvironmentVariables"][flag], "0")
        self.write("SpringBoard")
        self.write("phone", MachServices={"com.apple.commcenter.xpc": True})
        self.assertNotIn(flag, self.jobs()["com.apple.SpringBoard"]["EnvironmentVariables"])
        self.write("phone")
        self.write("CommCenter")
        self.assertNotIn(flag, self.jobs()["com.apple.SpringBoard"]["EnvironmentVariables"])

    def test_springboard_allocator_preserves_overrides_and_leaves_services_alone(self):
        self.assertEqual(self.jobs()["com.apple.SpringBoard"]["EnvironmentVariables"]["MallocSpaceEfficient"], "1")
        self.write("SpringBoard", EnvironmentVariables={"MallocSpaceEfficient": "0", "CUSTOM": "yes"})
        jobs = self.jobs()
        env = jobs["com.apple.SpringBoard"]["EnvironmentVariables"]
        self.assertEqual(env["CUSTOM"], "yes")
        self.assertEqual(env["MallocSpaceEfficient"], "0")
        self.assertNotIn("MallocSpaceEfficient", jobs["com.apple.backboardd"]["EnvironmentVariables"])

    def test_upgrading_does_not_replace_existing_mach_service_settings(self):
        for name in ("email.maild", "calaccessd"):
            self.write(name, MachServices={f"com.apple.{name}": {"ResetAtClose": True}}, ThrottleInterval=45)
        jobs = self.jobs("maild", "calaccessd")
        for label in ("com.apple.email.maild", "com.apple.calaccessd"):
            self.assertEqual(jobs[label]["MachServices"][label], {"ResetAtClose": True})
            self.assertEqual(jobs[label]["ThrottleInterval"], 45)
        mail = jobs["com.apple.email.maild"]["MachServices"]
        self.assertTrue(mail["com.apple.mobilemail.services.xpc"])
        self.assertTrue(mail["com.apple.usernotifications.delegate.com.apple.mobilemail"])
        self.assertTrue(jobs["com.apple.calaccessd"]["MachServices"]["com.apple.calaccessd.xpc"])

    def test_weather_events_survive_and_missing_daemons_are_not_started(self):
        events = {"com.apple.xpc.activity": {"refresh": {}}, "com.apple.nsurlsessiond-events": {}}
        self.write("weatherd", LaunchEvents=events, MachServices={"com.apple.weatherd.weatherkit": True})
        jobs = self.jobs("weatherd")
        self.assertEqual(jobs["com.apple.weatherd"]["LaunchEvents"], events)
        for label in ("com.apple.nsurlsessiond", "com.apple.email.maild", "com.apple.calaccessd"):
            self.assertNotIn(label, jobs)
        session = self.jobs("nsurlsessiond")["com.apple.nsurlsessiond"]
        self.assertTrue(session["MachServices"]["com.apple.nsurlsessiond"])
        self.assertFalse(session.get("RunAtLoad"))

    def test_native_daemons_preserve_weather_events_and_check_firmware(self):
        self.write("locationd", RunAtLoad=True, KeepAlive=True, StartInterval=1, LaunchEvents={"test": {}},
                   MachServices={"com.apple.locationd.simulation": True})
        events = {"com.apple.xpc.activity": {"refresh": {}}, "com.apple.nsurlsessiond-events": {}}
        self.write("weatherd", LaunchEvents=events, MachServices={"com.apple.weatherd.weatherkit": True})
        self.write("nsurlsessiond", MachServices={"com.apple.nsurlsessiond": True})
        for name in ("locationd", "idroid-location", "hakios-weather"):
            (self.root / name).write_bytes(name.encode())
        hashes = {p: hashlib.sha256((self.root / Path(p).name).read_bytes()).hexdigest() for p in firmware.FILES}
        with patch.dict(firmware.FILES, hashes):
            jobs = {"com.apple.weatherd.plist": plistlib.dumps({})}
            files = native_services(jobs, self.root, self.root)
            self.assertEqual(files[firmware.PROGRAM], b"locationd")
            location = plistlib.loads(jobs["com.apple.locationd.plist"])
            self.assertTrue(location["RunAtLoad"])
            self.assertTrue(location["MachServices"]["com.apple.locationd.simulation"])
            self.assertFalse({"KeepAlive", "LaunchEvents", "StartInterval"}.intersection(location))
            self.assertEqual(plistlib.loads(jobs["com.apple.weatherd.plist"])["LaunchEvents"], events)
            weather = plistlib.loads(jobs["com.hakios.weatherkit.plist"])
            self.assertFalse(weather.get("RunAtLoad"))
            self.assertFalse(weather.get("KeepAlive"))
            endpoint = weather["Sockets"]["Forecast"]
            self.assertEqual(endpoint["SockPathName"], "/private/var/run/hakios-weather.sock")
            self.assertEqual(endpoint["SockPathMode"], 0o600)
            self.assertEqual(endpoint["SockType"], "stream")
            for label, user in (("dev.idroid.location", "root"), ("com.hakios.weatherkit", "mobile")):
                job = plistlib.loads(jobs[label + ".plist"])
                self.assertEqual(job["UserName"], user)
                self.assertIn(job["ProgramArguments"][0].lstrip("/"), files)
            (self.root / "locationd").write_bytes(b"wrong version")
            with self.assertRaisesRegex(ValueError, "20F66"):
                native_services({}, self.root, self.root)


if __name__ == "__main__":
    unittest.main()
