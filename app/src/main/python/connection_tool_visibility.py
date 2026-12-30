"""Decide which AI-Lamp connection tool schemas to advertise to the model."""

from remote_catalog import MAIL_ACTION_GRANTS
from shared_connections import enabled_connection_grants

_TOOL_REQUIREMENTS = {
    "mail": {"mail": ("mail_read", *MAIL_ACTION_GRANTS)},
    "http_service": {"http": ("http_request",)},
    "ssh_list": {"ssh": ("ssh_exec", "ssh_sftp_readonly")},
    "ssh_list_dir": {"ssh": ("ssh_exec", "ssh_sftp_readonly")},
    "ssh_read_file": {"ssh": ("ssh_exec", "ssh_sftp_readonly")},
    "ssh_edit_file": {"ssh": ("ssh_exec",)},
    "ssh_exec": {"ssh": ("ssh_exec",)},
    "ssh_terminal": {"ssh": ("ssh_exec",)},
    "smb_browse": {"smb": ("smb_read", "smb_write")},
    "remote_download": {"ssh": ("ssh_exec", "ssh_sftp_readonly"), "smb": ("smb_read",)},
    "remote_upload": {"ssh": ("ssh_exec",), "smb": ("smb_write",)},
}


def hidden_connection_tools(data_dir, database):
    grants = enabled_connection_grants(data_dir, database) if database is not None else set()
    return frozenset(
        tool for tool, requirements in _TOOL_REQUIREMENTS.items()
        if not any((kind, operation) in grants
                   for kind, operations in requirements.items() for operation in operations)
    )
