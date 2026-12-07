package com.nabd.hms.platform.aggregator.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/** Demand vs coverage for [from, to]. edgeAvailable false = the Edge could not be reached (rows empty), not an error. */
@Schema(name = "AggregatorDemandReport")
public record AggregatorDemandReport(String region, String from, String to, boolean edgeAvailable, List<AggregatorDemandRow> rows) {
}
