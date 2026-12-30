"""The isolated phone build must never change app identity or inherit live entry points."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

from android_usb import APP, TEST, RUNNER
from check_android_lab import A, check
from prepare_android_lab import LAB, ROOT, stage


class AndroidLabTests(unittest.TestCase):
    def setUp(self):
        # Represent the actual merged inputs without requiring Android tooling in this suite.
        self.app = ET.parse(LAB / "android/device/AndroidManifest.xml").getroot()
        self.test = ET.parse(LAB / "android/device/test-manifest.xml").getroot()
        for root, name in ((self.app, APP), (self.test, TEST)):
            root.set("package", name)
            root.find("application").set(A + "debuggable", "true")
            for parent in root.iter():
                for elem in list(parent):
                    if elem.get("{http://schemas.android.com/tools}node") in ("remove", "removeAll"):
                        parent.remove(elem)
        ET.SubElement(self.app, "uses-permission",
                      {A + "name": APP + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"})
        self.window = self.app.find("application/activity")
        self.provider = self.app.find("application/provider")
        self.provider.set(A + "authorities", self.provider.get(A + "authorities").replace("${applicationId}", APP))
        for name in ("androidx.emoji2.text.EmojiCompatInitializer", "androidx.lifecycle.ProcessLifecycleInitializer",
                     "okhttp3.internal.platform.PlatformInitializer"):
            ET.SubElement(self.provider, "meta-data", {A + "name": name})
        self.runner = ET.SubElement(self.test, "instrumentation", {A + "targetPackage": APP, A + "name": RUNNER})
        check(self.app)
        check(self.test, companion=True)

    def test_refuses_overwriting_the_checkout_or_existing_destination(self):
        for destination in (ROOT, LAB / "untracked-stage", Path.cwd()):
            with self.subTest(destination=destination), self.assertRaises(ValueError):
                stage(destination)

    def test_wrong_target_or_runner_is_never_accepted(self):
        for element, field, value in ((self.test, "package", APP), (self.runner, A + "targetPackage", APP + ".debug"),
                                      (self.runner, A + "name", "another.Runner")):
            previous = element.get(field)
            element.set(field, value)
            with self.subTest(field=field), self.assertRaises(ValueError):
                check(self.test, companion=True)
            element.set(field, previous)

    def test_lab_window_is_restricted_and_no_legacy_permissions_or_providers(self):
        for element, field, value in (
                (self.app, "package", "org.hermesmobile.app"),
                (self.app.find("application"), A + "testOnly", "false"),
                (self.app.find("application"), A + "allowBackup", "true"),
                (self.window, A + "permission", ""),
                (self.provider, A + "exported", "true"),
                (self.provider, A + "authorities", "org.hermesmobile.app.debug.androidx-startup")):
            previous = element.get(field)
            element.set(field, value)
            with self.subTest(field=field), self.assertRaises(ValueError):
                check(self.app)
            element.set(field, previous)

    def test_rejects_additional_receivers_permissions_and_initializers(self):
        for parent, tag in ((self.app, "uses-permission"), (self.provider, "meta-data"),
                            (self.app.find("application"), "service"), (self.window, "intent-filter"),
                            (self.app.find("application"), "receiver")):
            entry = ET.SubElement(parent, tag, {A + "name": "unexpected"})
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                check(self.app)
            parent.remove(entry)
        ET.SubElement(self.test.find("application"), "provider")
        with self.assertRaises(ValueError):
            check(self.test, companion=True)

    def test_cleartext_scope_is_limited_to_fixture_names(self):
        network = ET.parse(LAB / "android/device/browser_lab_network.xml").getroot()
        self.assertEqual(network.find("base-config").get("cleartextTrafficPermitted"), "false")
        domain, = network.findall("domain-config")
        self.assertEqual(domain.get("cleartextTrafficPermitted"), "true")
        self.assertEqual({entry.text for entry in domain.findall("domain")}, {"127.0.0.1", "hermes-webapp.test"})
        self.assertTrue(all(not entry.attrib for entry in domain.findall("domain")))
