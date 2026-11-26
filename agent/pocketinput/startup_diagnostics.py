"""Keep privacy-safe crash diagnostics in the local log folder."""

import faulthandler
import logging
import threading
from contextlib import contextmanager

LOG = logging.getLogger(__name__)
FAULT_LOG_LIMIT = 256 * 1024


@contextmanager
def crash_diagnostics(directory):
    path = directory / "fault.log"
    fault_file = None
    try:
        if path.exists() and path.stat().st_size > FAULT_LOG_LIMIT:
            path.replace(path.with_suffix(".log.1"))
        fault_file = path.open("ab")
        faulthandler.enable(file=fault_file, all_threads=True)
    except (OSError, RuntimeError) as error:
        if fault_file is not None:
            fault_file.close()
            fault_file = None
        LOG.warning("fault_log_unavailable reason=%s", type(error).__name__)

    def background_error(arguments):
        if arguments.exc_type is not SystemExit:
            LOG.error("worker_failed reason=%s", arguments.exc_type.__name__)

    previous_hook = threading.excepthook
    threading.excepthook = background_error
    try:
        yield
    finally:
        threading.excepthook = previous_hook
        if fault_file is not None:
            faulthandler.disable()
            fault_file.close()
