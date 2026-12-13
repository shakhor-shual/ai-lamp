"""Restrict passive gateways to the local UI and pause their cron scheduler."""

from contextlib import ExitStack, contextmanager


@contextmanager
def passive_runtime(channel_manager, cron_service, gateway_runtime):
    """Keep the saved configuration portable while suppressing passive workers."""
    channel_section = channel_manager._channel_section

    def local_channel_only(manager, name, **options):
        if name == "websocket":
            return channel_section(manager, name, **options)
        return None

    async def pause_cron(service):
        service.stop()

    async def reject_cron_job(_service, _job_id, force=False):
        return False

    def skip_system_job(_service, job):
        return job

    def keep_system_job(_service, _job_id):
        return False

    with ExitStack() as patches:
        for target, name, replacement in (
            (channel_manager, "_channel_section", local_channel_only),
            (cron_service, "start", pause_cron),
            (cron_service, "run_job", reject_cron_job),
            (cron_service, "register_system_job", skip_system_job),
            (cron_service, "remove_system_job", keep_system_job),
            (gateway_runtime, "_migrate_cron_store", lambda _config: None),
            (gateway_runtime, "_advance_dream_cursor_if_behind", lambda _memory: None),
        ):
            patches.callback(setattr, target, name, getattr(target, name))
            setattr(target, name, replacement)
        yield
