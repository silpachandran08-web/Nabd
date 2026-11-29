package com.nabd.control.ops;

import java.util.Map;

/** PLT-063: one cell's regional aggregate (Core GET /internal/v1/ops/summary). Throws on any failure: the caller shows the region as unavailable. */
public interface CellOpsClient {

    Map<String, Object> summary(String cell);
}
