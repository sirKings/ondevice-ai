import copy
import hashlib
import io
import json
from pathlib import Path
import stat
import unittest
from unittest.mock import patch
import zipfile

import maven
import maven_nested
import test_maven as fixtures

archive = fixtures.archive


class SupplementalMavenNoticeTest(unittest.TestCase):
    def setUp(self):
        self.fixture = fixtures.MavenNoticeTest(methodName="runTest")
        self.fixture.setUp()
        self.addCleanup(self.fixture.doCleanups)
        self.root = self.fixture.root
        self.baseline = self.root / "baseline.json"
        self.output = self.root / "supplemental"

    def prepare(self, entries):
        self.fixture.selected(archive(entries))
        report, _ = self.fixture.run_collect()
        self.baseline.write_bytes(maven._serialized(report))
        self.sha = hashlib.sha256(self.baseline.read_bytes()).hexdigest()
        self.count = report["counts"]["uninspectedNestedArchiveCount"]
        return report

    def collect(self, **changes):
        arguments = {"inventory_path": self.fixture.input, "baseline_path": self.baseline,
                     "baseline_sha256": self.sha, "cache_root": self.fixture.cache,
                     "expected_member_count": self.count}
        arguments.update(changes)
        return maven_nested.collect(**arguments)

    def test_preserves_duplicate_occurrences_exact_crlf_and_non_utf8_bytes(self):
        first = archive([("META-INF/LICENSE", b"first\r\n"), ("META-INF/LICENSE", b"\xff\0")])
        self.prepare([("lint.jar", first), ("lint.jar", archive([("NOTICE", b"second\n")]))])
        original = self.baseline.read_bytes()
        report, texts = self.collect()
        members = report["artifacts"][0]["auxiliaryMembers"]
        self.assertEqual(report["counts"]["inspectedRecordedMemberCount"], 2)
        self.assertEqual([m["memberIndexes"] for m in members], [[0], [1]])
        self.assertEqual([c["memberIndexes"] for c in members[0]["candidates"]], [[0, 0], [0, 1]])
        self.assertEqual(members[0]["duplicateMemberOccurrenceCount"], 1)
        self.assertIn(b"first\r\n", texts.values())
        self.assertIn(b"\xff\0", texts.values())
        self.assertEqual(members[0]["candidates"][1]["encoding"], "unverified-non-utf8")
        receipt = maven_nested.write_output(self.output, report, texts)
        self.assertEqual(self.baseline.read_bytes(), original)
        for row in receipt["texts"]:
            self.assertEqual(hashlib.sha256((self.output/row["path"]).read_bytes()).hexdigest(),row["sha256"])
        self.assertFalse(report["legalClearance"])
        self.assertFalse(report["shippingContentDecisionMade"])
        self.assertNotIn(str(self.fixture.cache),json.dumps(report))
        self.assertNotIn("Do not copy POM contacts",json.dumps(report))

    def test_reports_further_archives_without_claiming_inspection(self):
        inner = archive([("deep.zip", archive([("LICENSE", b"uninspected")])), ("package/Foo.class", b"class")])
        self.prepare([("inspector.jar", inner), ("annotations.zip", archive([("annotations.xml", b"xml")]))])
        report, texts = self.collect()
        self.assertEqual(report["counts"]["remainingUninspectedNestedArchiveCount"], 1)
        self.assertEqual(report["counts"]["candidateOccurrenceCount"], 0)
        self.assertEqual(texts,{})
        self.assertEqual(report["artifacts"][0]["auxiliaryMembers"][0]["remainingUninspectedNestedArchives"][0]["memberPath"],
                         ["inspector.jar","deep.zip"])

    def test_empty_and_index_statuses_remain_distinct(self):
        self.prepare([("lint.jar",archive([("LICENSE",b"")])),
                      ("annotations.zip",archive([("third-party-licenses.json",b'{"a":1}')]))])
        report,_=self.collect()
        self.assertEqual(report["counts"]["auxiliaryStatuses"],{"EMPTY_BUNDLE":1,"INDEX_ONLY":1})

    def test_baseline_digest_and_explicit_member_count_required(self):
        self.prepare([("lint.jar",archive([]))])
        for changes in ({"baseline_sha256":"0"*64},{"baseline_sha256":"abcd"},
                        {"expected_member_count":0},{"expected_member_count":True},
                        {"expected_member_count":4097}):
            with self.subTest(changes=changes),self.assertRaises(maven.NoticeError):self.collect(**changes)

    def test_changed_or_forged_baseline_cannot_be_relabelled(self):
        report=self.prepare([("lint.jar",archive([]))])
        report["artifacts"][0]["uninspectedNestedArchives"][0]["memberIndexes"]=[999]
        self.baseline.write_bytes(maven._serialized(report));self.sha=hashlib.sha256(self.baseline.read_bytes()).hexdigest()
        with self.assertRaises(maven.NoticeError):self.collect()

    def test_changed_selected_archive_is_rejected_against_inventory(self):
        self.prepare([("lint.jar",archive([]))])
        path=next(self.fixture.cache.rglob('*.aar'));path.write_bytes(b"changed")
        with self.assertRaises(maven.NoticeError):self.collect()

    def test_arbitrary_recorded_archive_names_stay_outside_policy(self):
        self.prepare([("other.zip",archive([("LICENSE",b"not silently selected")]))])
        with self.assertRaises(maven.NoticeError):self.collect()

    def test_non_aar_outer_archives_stay_outside_policy(self):
        self.fixture.selected(archive([("lint.jar",archive([]))]),"jar")
        report,_=self.fixture.run_collect();self.baseline.write_bytes(maven._serialized(report))
        self.sha=hashlib.sha256(self.baseline.read_bytes()).hexdigest();self.count=1
        with self.assertRaises(maven.NoticeError):self.collect()

    def test_nested_traversal_absolute_and_special_members_rejected(self):
        for name in ['../LICENSE','/LICENSE','a\\LICENSE']:
            with self.subTest(name=name):
                self.prepare([('lint.jar',archive([(name,b'text')]))])
                with self.assertRaises(maven.NoticeError):self.collect()
        info=zipfile.ZipInfo('LICENSE');info.create_system=3;info.external_attr=(stat.S_IFLNK|0o777)<<16
        self.prepare([('lint.jar',archive([(info,b'target')]))])
        with self.assertRaises(maven.NoticeError):self.collect()

    def test_malformed_nested_archive_rejected(self):
        self.prepare([('lint.jar',b'not-a-zip')])
        with self.assertRaises(zipfile.BadZipFile):self.collect()

    def test_nested_compression_bomb_rejected_before_reading_text(self):
        self.prepare([('lint.jar',archive([('LICENSE',b'a'*100000)],zipfile.ZIP_DEFLATED))])
        with self.assertRaises(maven.NoticeError):self.collect()

    def test_member_count_and_candidate_size_limits_apply(self):
        with patch.object(maven,'MAX_TEXT',8):
            self.prepare([('lint.jar',archive([('LICENSE',b'a'*16)]))])
            with self.assertRaisesRegex(maven.NoticeError,'Selected archive member exceeds its size bound'):self.collect()
        with patch.object(maven,'MAX_MEMBERS',1):
            self.prepare([('lint.jar',archive([('a',b''),('b',b'')]))])
            with self.assertRaisesRegex(maven.NoticeError,'Auxiliary archive exceeds member-count bound'):self.collect()

    def test_repeated_candidates_respect_global_processing_bound(self):
        with patch.object(maven,'MAX_TEXT_TOTAL',10):
            self.prepare([('lint.jar',archive([('LICENSE',b'a'*8),('NOTICE',b'a'*8)]))])
            with self.assertRaisesRegex(maven.NoticeError,'Auxiliary text processing exceeds bound'):self.collect()

    def test_output_overwrite_and_symlink_parent_rejected(self):
        self.prepare([('lint.jar',archive([('LICENSE',b'notice')]))])
        report,texts=self.collect();maven_nested.write_output(self.output,report,texts)
        with self.assertRaises(maven.NoticeError):maven_nested.write_output(self.output,report,texts)
        target=self.root/'outside';target.mkdir();link=self.root/'link';link.symlink_to(target,target_is_directory=True)
        with self.assertRaises(maven.NoticeError):maven_nested.write_output(link/'new',report,texts)
        self.assertFalse((target/'new').exists())

    def test_output_requires_exact_candidate_content_and_paths(self):
        self.prepare([('lint.jar',archive([('LICENSE',b'notice')]))])
        report,texts=self.collect()
        with self.assertRaises(maven.NoticeError):maven_nested.write_output(self.output,report,{next(iter(texts)):b'changed'})
        changed=copy.deepcopy(report);changed['artifacts'][0]['auxiliaryMembers'][0]['candidates'][0]['textPath']='../escape'
        with self.assertRaises(maven.NoticeError):maven_nested.write_output(self.output,changed,texts)
        self.assertFalse(self.output.exists())

    def test_baseline_change_during_inspection_is_rejected(self):
        self.prepare([('lint.jar',archive([('LICENSE',b'notice')]))])
        scan = maven_nested.scan_nested
        def change(*args):
            result=scan(*args)
            self.baseline.write_text('{}')
            return result
        with patch.object(maven_nested,'scan_nested',side_effect=change):
            with self.assertRaisesRegex(maven.NoticeError,'Baseline report changed during supplemental inspection'):
                self.collect()

    def test_cli_rejects_bad_inputs_without_raw_paths(self):
        self.prepare([('lint.jar',archive([]))])
        import contextlib
        stderr,stdout=io.StringIO(),io.StringIO()
        with contextlib.redirect_stderr(stderr),contextlib.redirect_stdout(stdout):
            result=maven_nested.main(['--inventory',str(self.fixture.input),'--cache-root',str(self.fixture.cache),
                                     '--baseline-report',str(self.baseline),'--baseline-report-sha256','0'*64,
                                     '--expected-member-count','1','--output',str(self.output)])
        self.assertEqual(result,2);self.assertNotIn(str(self.root),stderr.getvalue());self.assertFalse(self.output.exists())


if __name__=='__main__':unittest.main()
