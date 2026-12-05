package com.nabd.hms.engagement.dto;

import java.util.List;

public record CallbackPage(List<CallbackItem> items, String nextCursor) {
}
