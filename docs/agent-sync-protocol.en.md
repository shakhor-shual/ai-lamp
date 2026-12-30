# SQLite replication and role handoff

[Русский](agent-sync-protocol.md) · [Polski](agent-sync-protocol.pl.md)

The role belongs to the assistant UUID. The owner can accept new messages and run scheduled jobs and conflicting channels. Other devices can retain copies of the profile. Opening a remote chat uses the existing gateway. Role handoff changes which gateway owns execution.

On a supported handoff, the devices can compare the SQLite state, transfer just the role if the database matches, or synchronize the source snapshot. When incremental transfer fails validation, the receiver can request a full SQLite snapshot. A full profile import is a separate operation. Handoff also reconciles supported portable files and credentials.

See the [protocol details and recovery states](agent-sync-protocol.md) and [storage map](android-database-storage.en.md).
