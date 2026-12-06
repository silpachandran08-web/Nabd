package com.nabd.hms.platform.aggregator.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** One geohash-5 area x specialty. area "none" = searches that sent no position; specialty "any" = no mapped specialty. */
@Schema(name = "AggregatorDemandRow")
public record AggregatorDemandRow(String area, String specialty, long searches, long unmatched, long listedClinics) {
}
