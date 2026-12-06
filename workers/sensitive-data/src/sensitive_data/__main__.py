"""Entry point: ``python -m sensitive_data`` (or the ``sensitive-data`` script).

Exit codes: 0 after SIGTERM/SIGINT (finished offsets committed), 1 for bad configuration, 2 when
core or Keycloak refuse the worker's credentials (restarting won't help until they're fixed).
"""

from __future__ import annotations

import logging
import signal
import sys
import threading

import httpx

from . import SCANNER, logs
from .config import ConfigError, Settings
from .consumer import Processor
from .core_api import CoreApi, FatalError, TokenSource
from .detectors import DetectorConfigError, load_detectors
from .scanner import Scanner

log = logging.getLogger("sensitive_data")


def main() -> int:
    try:
        settings = Settings.from_env()
        logs.configure(settings.log_level)
        detectors = load_detectors(settings.detectors, settings.detector_plugins, settings.entropy_threshold)
    except (ConfigError, DetectorConfigError) as e:
        logs.configure()
        log.error("bad configuration", extra={"fields": {"reason": str(e)}})
        return 1

    # imported here so the scanner and its tests don't need librdkafka
    from .kafka import KafkaConsumer

    stop = threading.Event()
    for sig in (signal.SIGTERM, signal.SIGINT):
        signal.signal(sig, lambda *_: stop.set())

    with httpx.Client(timeout=settings.http_timeout_seconds) as http:
        tokens = TokenSource(
            http, settings.token_url, settings.client_id, settings.client_secret, settings.token_host_header
        )
        consumer = KafkaConsumer(settings)
        processor = Processor(
            consumer, CoreApi(http, settings.api_url, tokens), Scanner(detectors), settings.retry
        )
        consumer.subscribe(settings.topic, processor.on_assign, processor.on_revoke, processor.on_lost)
        log.info(
            "started",
            extra={
                "fields": {
                    "scanner": SCANNER,
                    "topic": settings.topic,
                    "group": settings.group_id,
                    "detectors": sorted({d.name for d in detectors}),
                }
            },
        )
        code = 0
        try:
            processor.run(stop)
        except FatalError as e:
            log.error("stopping: the worker's credentials are refused", extra={"fields": {"reason": str(e)}})
            code = 2
        finally:
            processor.shutdown()
            consumer.close()
        log.info("stopped")
        return code


if __name__ == "__main__":
    sys.exit(main())
