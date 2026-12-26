# Optional ERP & Webhook Integrations

ShelfPulse AI provides configurable connector presets via `InventorySyncConnector`. Configure HTTPS endpoints, authorization tokens and presets in **History → Settings**. Automatic delivery is not a guarantee of successful remote reconciliation; unresolved deliveries must be reviewed.

```mermaid
flowchart LR
    App["ShelfPulse AI<br/>Audit Session"] --> WorkMgr["WorkManager<br/>SyncAuditWorker"]
    WorkMgr --> NetCheck{"Network Connected?"}
    NetCheck -- "No (Offline)" --> Queue[("Room DB v8<br/>status: QUEUED")]
    Queue -. "Reconnected" .-> WorkMgr
    NetCheck -- "Yes" --> Dispatcher{"Connector Preset"}
    Dispatcher --> Webhook["Generic Webhook<br/>(n8n / Zapier / POS)"]
    Dispatcher --> InvenTree["InvenTree REST API<br/>(/api/stock/count/)"]
    Dispatcher --> ERPNext["ERPNext API<br/>(Stock Reconciliation)"]
```

## Supported Presets & JSON Payloads

The following are illustrative request examples using the historical schema/version; they do not prove compatibility with a specific live ERP deployment.

### 1. Generic Webhook (`GENERIC_WEBHOOK`)
Standardized JSON payload ideal for automation webhooks (n8n, Zapier, Make, Node-RED, or custom POS backends):

```json
{
  "event": "inventory.audit.completed",
  "version": "2.4.0",
  "timestamp": 1732262400000,
  "session": {
    "sessionId": 42,
    "timestamp": 1732262400000,
    "frontFacings": 24,
    "depthMultiplier": 3,
    "totalCount": 72,
    "operatorNotes": "Shelf A-12 Beverage Row",
    "mode": "SNAP_VERIFY_SAHI_3X3",
    "barcode": "5449000000996",
    "productName": "Coca-Cola Original 330ml",
    "expectedStock": 80,
    "unitPrice": 1.50,
    "discrepancy": -8
  },
  "detections": [
    {
      "index": 1,
      "confidence": 0.892,
      "box": { "x1": 0.125, "y1": 0.340, "x2": 0.220, "y2": 0.610 },
      "skuId": "5449000000996"
    }
  ]
}
```

### 2. InvenTree REST API (`INVENTREE_REST`)
Direct integration with [InvenTree](https://inventree.org/) open-source inventory management:
- Endpoint: `POST https://inventree.yourdomain.com/api/stock/count/`
- Authorization: `Bearer <token>`

```json
{
  "barcode": "5449000000996",
  "quantity": 72,
  "notes": "ShelfPulse AI Audit #42 (Mode: SNAP_VERIFY_SAHI_3X3, Expected: 80, Diff: -8)"
}
```

### 3. ERPNext Stock Reconciliation (`ERPNEXT_STOCK_RECONCILIATION`)
Direct integration with [ERPNext / Frappe](https://erpnext.com/) stock ledger:
- Endpoint: `POST https://erpnext.yourdomain.com/api/resource/Stock%20Reconciliation`
- Authorization: `token <api_key>:<api_secret>`

```json
{
  "doctype": "Stock Reconciliation",
  "purpose": "Stock Reconciliation",
  "items": [
    {
      "item_code": "5449000000996",
      "qty": 72,
      "valuation_rate": 1.50
    }
  ]
}
```

## Security & Sync Guarantees

- HTTPS is required for production sync; credentials use Keystore-backed encrypted preferences (fail closed).
- Protocol fixture tests verify request formatting, HTTPS enforcement, sanitized errors, and scoped local fixture behavior for supported presets. Actual merchant ERP deployments and delivery reconciliation require independent verification.
- Deletion of an audit session is blocked while a delivery is in progress or remains unresolved.
