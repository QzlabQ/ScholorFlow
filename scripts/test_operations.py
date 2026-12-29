import unittest
from xml.etree import ElementTree as ET

from check_operations import observations, summary


def operation(name):
    return {"operationId": name, "responses": {"200": {}, "403": {}}}


def suite(events):
    case = ET.Element("testcase", classname="org.test.AccountIT", name="checksAccess")
    ET.SubElement(case, "system-out").text = events
    root = ET.Element("testsuite")
    root.append(case)
    return root


class OperationsTest(unittest.TestCase):
    paths = {"/users/{user_id}": {"get": operation("readUser")}}
    success = "SF_OPERATION GET /api/v1/users/{id} 200\n"
    denied = "SF_OPERATION GET /api/v1/users/{id} 403\n"

    def test_matches_templates_and_names_without_copying_logs(self):
        events = "private input\n" + self.success * 2 + self.denied
        report, ok = summary(self.paths, observations([suite(events)]))
        self.assertTrue(ok)
        self.assertEqual(report.count("AccountIT.checksAccess"), 2)
        self.assertNotIn("private input", report)

    def test_different_method_path_or_undocumented_status_cannot_supply_negative(self):
        for change in ("GET POST", "users accounts", "403 500"):
            with self.subTest(change=change):
                events = self.success + self.denied.replace(*change.split())
                self.assertFalse(summary(self.paths, observations([suite(events)]))[1])

    def test_unexpected_response_fails_even_with_both_examples(self):
        events = self.success + self.denied + self.denied.replace("403", "500")
        report, ok = summary(self.paths, observations([suite(events)]))
        self.assertFalse(ok)
        self.assertIn("500", report)

    def test_undeclared_redirect_is_reported_despite_valid_examples(self):
        events = self.success + self.denied + self.denied.replace("403", "302")
        report, ok = summary(self.paths, observations([suite(events)]))
        self.assertFalse(ok)
        self.assertIn("0/1", report)
        self.assertIn("302", report)

    def test_declared_redirect_is_neither_positive_nor_negative(self):
        op = operation("readUser")
        op["responses"]["302"] = {}
        paths = {"/users/{user_id}": {"get": op}}
        redirect = self.denied.replace("403", "302")
        for events in (self.success, self.denied):
            with self.subTest(events=events):
                self.assertFalse(summary(paths, observations([suite(events + redirect)]))[1])
        self.assertTrue(summary(paths, observations([suite(self.success + self.denied + redirect)]))[1])

    def test_new_definition_with_no_requests_fails(self):
        paths = {**self.paths, "/users": {"post": operation("createUser")}}
        report, ok = summary(paths, observations([suite(self.success + self.denied)]))
        self.assertFalse(ok)
        self.assertIn("1/2", report)
        self.assertIn("createUser", report)

    def test_rejects_duplicate_ids_and_empty_spec(self):
        for paths in ({}, {**self.paths, "/extra": {"get": operation("readUser")}}):
            with self.assertRaises(ValueError):
                summary(paths, {})

    def test_rejects_failed_or_skipped_cases(self):
        for tag in ("failure", "skipped", "error"):
            root = suite(self.success + self.denied)
            ET.SubElement(root[0], tag)
            with self.assertRaises(ValueError):
                observations([root])
