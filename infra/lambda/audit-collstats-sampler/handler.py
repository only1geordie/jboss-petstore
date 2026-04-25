"""
audit-collstats-sampler — emits the AuditCollectionStats CloudWatch metric
that replaces the legacy MongoDB $collStats aggregation pipeline.

Trigger:  EventBridge Scheduler, rate(5 minutes)
Source:   Amazon DocumentDB cluster, collection audit.order_events
Sink:     CloudWatch namespace ACME/OrderService,
          metric name order_audit_collection_stats

DocumentDB has no $collStats stage (Mongo -> DocumentDB Migration Guide,
"Incompatible features" table). The replacement is "Background sampling
job -> CloudWatch custom metric". This Lambda is that sampler.

Connection string is read from Secrets Manager at id
docdb/order-service/{env} (shape {"uri":"..."}); env is the APP_ENV env var.
"""

from __future__ import annotations

import json
import os
import time

import boto3  # provided by the Lambda runtime
from pymongo import MongoClient

CW = boto3.client("cloudwatch")
SM = boto3.client("secretsmanager")

NAMESPACE = "ACME/OrderService"
METRIC_NAME = "order_audit_collection_stats"


def _resolve_uri() -> str:
    env = os.environ["APP_ENV"]
    secret_id = f"docdb/order-service/{env}"
    raw = SM.get_secret_value(SecretId=secret_id)["SecretString"]
    payload = json.loads(raw)
    return payload["uri"]


def _sample(uri: str) -> dict:
    client = MongoClient(uri)
    try:
        db = client.get_database("audit")
        coll = db.get_collection("order_events")
        # collStats command IS supported on DocumentDB at the COMMAND level
        # (not as a $collStats aggregation stage). Wire it through runCommand.
        stats = db.command({"collStats": "order_events"})
        # estimatedDocumentCount is supported on DocumentDB and avoids a
        # full COLLSCAN.
        doc_count = coll.estimated_document_count()
        return {
            "ts_millis": int(time.time() * 1000),
            "document_count": int(doc_count),
            "size_bytes": int(stats.get("size", 0)),
            "avg_obj_size": int(stats.get("avgObjSize", 0)),
        }
    finally:
        client.close()


def _publish(sample: dict) -> None:
    env = os.environ["APP_ENV"]
    dimensions = [
        {"Name": "Environment", "Value": env},
        {"Name": "Collection", "Value": "order_events"},
    ]
    CW.put_metric_data(
        Namespace=NAMESPACE,
        MetricData=[
            {
                "MetricName": METRIC_NAME,
                "Dimensions": dimensions,
                "Unit": "Count",
                "Value": float(sample["document_count"]),
                "StorageResolution": 60,
            },
            {
                "MetricName": f"{METRIC_NAME}_size_bytes",
                "Dimensions": dimensions,
                "Unit": "Bytes",
                "Value": float(sample["size_bytes"]),
                "StorageResolution": 60,
            },
            {
                "MetricName": f"{METRIC_NAME}_avg_obj_size",
                "Dimensions": dimensions,
                "Unit": "Bytes",
                "Value": float(sample["avg_obj_size"]),
                "StorageResolution": 60,
            },
        ],
    )


def handler(event, context):  # noqa: D401, ANN001 — Lambda contract
    uri = _resolve_uri()
    sample = _sample(uri)
    _publish(sample)
    return {
        "statusCode": 200,
        "body": json.dumps({"event": "audit_collstats_sampled", **sample}),
    }
