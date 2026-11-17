package com.stayora.reserve.booking;

import java.sql.ResultSet;
import java.sql.SQLException;

final class BookingState {
    final long id;
    final long userId;
    final String requestId;
    final String digest;
    final String ownerToken;
    final String status;
    final long hotelId;
    final long typeId;
    final long startMs;
    final long endMs;
    final long processingDeadline;
    final long roomId;
    final String attemptToken;
    final long attemptDeadline;
    final String attemptNamespace;
    final String orderNo;
    final String failureCode;
    final int resultStatus;
    final boolean releasePending;

    BookingState(ResultSet row) throws SQLException {
        id = row.getLong("id");
        userId = row.getLong("user_id");
        requestId = row.getString("request_id");
        digest = row.getString("request_digest");
        ownerToken = row.getString("owner_token");
        status = row.getString("status");
        hotelId = row.getLong("hotel_id");
        typeId = row.getLong("room_type_id");
        startMs = row.getLong("start_ms");
        endMs = row.getLong("end_ms");
        processingDeadline = row.getLong("processing_deadline_ms");
        roomId = row.getLong("room_id");
        attemptToken = row.getString("attempt_token");
        attemptDeadline = row.getLong("attempt_deadline_ms");
        attemptNamespace = row.getString("attempt_namespace");
        orderNo = row.getString("order_no");
        failureCode = row.getString("failure_code");
        resultStatus = row.getInt("result_status");
        releasePending = row.getBoolean("release_pending");
    }

    boolean processing() {
        return "PROCESSING".equals(status);
    }

    boolean succeeded() {
        return "SUCCEEDED".equals(status);
    }
}
