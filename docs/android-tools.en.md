# AI-Lamp tools for nanobot on Android

[Русский](android-tools.md) · [Polski](android-tools.pl.md)

Configure connections under **Resources and services → External connections**. Then grant access in the assistant's settings. Connection settings and credentials belong to the device. Review permissions on the receiving device after a full profile import.

| Area | Tools |
| --- | --- |
| Long-term memory | `memory_recall`, `memory_recall_context`, `memory_sql`. Full-text and vector recall, surrounding context and limited read-only SQL. Vector recall requires embeddings. |
| SSH and SFTP | `ssh_list`, `ssh_list_dir`, `ssh_read_file`, `ssh_edit_file`, `ssh_exec`, `ssh_terminal`. Read-only SFTP and command execution have separate permissions. |
| SMB and file transfer | `smb_browse`, `remote_download`, `remote_upload`. Download and upload respect the permissions of each SMB or SSH connection. |
| Mail and HTTP | `mail`, `http_service`. Available actions depend on the profile's grants. |
| Documents | `document_file` for supported local document formats. |

AI-Lamp omits connection tool schemas from the model's tool list when the assistant has no applicable grant. Tools also check permissions at invocation. VPN profiles provide device-level connectivity.

See [device storage and grants](android-database-storage.en.md).
