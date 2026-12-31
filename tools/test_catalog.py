import io
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import catalog


class CatalogTest(unittest.TestCase):
    def test_public_only(self):
        self.assertTrue(catalog.public_hls("https://tv.example.org/ok.m3u8"))
        for part in ["127.0.0.1", "[::1]", "user@tv.example", "home.local", "tv.example:1234",
                     "tv.example:abc", "tv.home", "电视.example", "server.lan", "tv.example\\"]:
            self.assertFalse(catalog.public_hls("https://" + part + "/live.m3u8"))
        for part in ["a.m3u8?token=123", "a.m3u8#b", "x" * 100 + "/a.m3u8", "a.mp4"]:
            self.assertFalse(catalog.public_hls("http://tv.example.org/" + part))

    def test_dedup_and_promotions(self):
        row = "CCTV5PLUS,https://tv.example.org/a.m3u8\n"
        text = "央视频道,#genre#\n" + row * 2 + "支持作者,https://tv.example.org/b.m3u8\n"
        self.assertEqual(catalog.build("community", text), "央视,#genre#\nCCTV-5+,https://tv.example.org/a.m3u8\n")
        self.assertEqual(catalog.build("community", "<html>error</html>"), "")
        self.assertEqual(catalog.build("directory", ""), "")
        for line in ["#EXTVLCOPT:http-referrer=a", "#KODIPROP:foo"]:
            self.assertEqual(catalog.build("directory", "#EXTINF:-1,TV\n" + line + "\nhttps://tv.example.org/a.m3u8"), "")

    def test_retain_last_good_copy_per_feed(self):
        def playlist(count):
            return "地方,#genre#\n" + "".join(f"台{i},http://tv.example/{i}.m3u8\n" for i in range(count))

        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, OUTPUT_DIR=tmp):
            path = Path(tmp, "community.txt")
            path.write_text(playlist(20), encoding="utf8")
            second = "".join(f"#EXTINF:-1,Station{i} (720p)\nhttps://tv.example/{i}.m3u8\n" for i in range(10))
            with patch("catalog.urlopen", side_effect=[io.BytesIO(playlist(10).encode()), io.BytesIO(second.encode())]):
                catalog.main()
            self.assertEqual(path.read_text("utf8"), playlist(20))
            self.assertEqual(catalog.count(Path(tmp, "directory.txt").read_text("utf8")), 10)
            with patch("catalog.urlopen", side_effect=OSError), self.assertRaises(SystemExit):
                catalog.main()
            self.assertEqual(path.read_text("utf8"), playlist(20))
