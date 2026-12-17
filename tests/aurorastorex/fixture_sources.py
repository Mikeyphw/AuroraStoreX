# SPDX-License-Identifier: GPL-3.0-or-later
from pathlib import Path
import hashlib

ROOT = Path(__file__).resolve().parent / 'fixtures'
PREIMAGES = {
    'ManualDownloadScreen.kt': ('compose/ui/details/', '18f27bfce8dd198189698c0743e54338c04d6066'),
    'backup_rules.xml': ('app/src/main/res/xml/', '16927c515d08d0f3e1181e7a98fa0dd8bb8ea414'),
    'backup_rules_legacy.xml': ('app/src/main/res/xml/', 'ac5762362ba5282a26ad83356c9cb92076d1b1a3'),
    'DownloadsViewModel.kt': ('viewmodel/downloads/', '5805bcf000639b274206e2bd703221e392aab20e'),
    'NotificationsViewModel.kt': ('viewmodel/notifications/', '9b5a0c2bfb655729f1745230c16114bf87441049'),
    'DownloadHelper.kt': ('data/helper/', 'dad9024c4d9c3ef71f04dc21b868a1d57cc81c63'),
    'DownloadWorker.kt': ('data/work/', '6bbb80e90fedcd640fd8a579dce42d155746930b'),
    'DownloadDao.kt': ('data/room/download/', '477d77b68e3db7963549170d3eba90e1cd5dcb68'),
    'CacheWorker.kt': ('data/work/', '1129210180783b70a72da8b6dc2a61c720aa80bb'),
    'NotificationUtil.kt': ('util/', 'f149ed37b9b9fab3bd4b68bc1d195893cd5c2d0a'),
    'DownloadCancelReceiver.kt': ('data/receiver/', '8534f669edc3cd9ef8e7182d04a1981ac6ffbddc'),
    'DownloadRetryReceiver.kt': ('data/receiver/', '15a0759c44cd63fc1e569aab842210a91e7911ef'),
    'InstallActivity.kt': ('data/activity/', 'c5c43ba7eac62280c75a070b1d3918a99895565d'),
    'InstallerBase.kt': ('data/installer/base/', 'e7f0f799f9b641ba8ecdf79c44777826ac6a9042'),
    'BaseInstallerStatusReceiver.kt': ('data/receiver/', '5e99059d48e7889b9c076a22036646bf9f46c269'),
}


def install_download_preimages(repo):
    for name, (folder, expected) in PREIMAGES.items():
        data = (ROOT / name).read_bytes()
        assert hashlib.sha1(b'blob ' + str(len(data)).encode() + b'\0' + data).hexdigest() == expected
        dest = repo / ((folder if folder.startswith('app/') else 'app/src/main/java/com/aurora/store/' + folder) + name)
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(data)
