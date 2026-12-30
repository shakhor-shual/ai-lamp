# External connection catalog

[Русский](remote-connections.md) · [Polski](remote-connections.pl.md)

Open **Resources and services → External connections** to set up SSH, SMB, mail or HTTP profiles. Use assistant permissions to grant individual operations. For SSH, read-only SFTP and file or command access are distinct. SMB browsing, downloads and uploads depend on the granted operation. Mail read, send and delete can be granted separately.

The catalog and credential store are shared by the device. Assistant grants live in its profile database. A full export includes the subset of resources referenced by that assistant. For protected archives, credentials can travel with that subset. For an open ZIP, AI-Lamp asks separately whether to include secrets. Review grants when importing on another device.

See [Android tools](android-tools.en.md), [storage](android-database-storage.en.md) and the [detailed catalog and tool reference](remote-connections.md).
