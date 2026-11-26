package ai.datatalk.mcp.database;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class BoundedRows {
    private final ObjectMapper mapper;
    private final int maxRows;
    private final int maxBytes;
    private final List<Map<String, Object>> rows = new ArrayList<>();
    private int bytes;
    private boolean truncated;

    BoundedRows(ObjectMapper mapper, int maxRows, int maxBytes) {
        this.mapper = mapper;
        this.maxRows = maxRows;
        this.maxBytes = maxBytes;
    }

    boolean append(Map<String, Object> row) {
        if (rows.size() >= maxRows) {
            truncated = true;
            return false;
        }
        try {
            int size = mapper.writeValueAsBytes(row).length + 1;
            if (size > maxBytes - bytes) {
                truncated = true;
                return false;
            }
            rows.add(row);
            bytes += size;
            return true;
        } catch (JsonProcessingException error) {
            throw new DatabaseFailure("RESULT_SERIALIZATION_FAILED", "The database result could not be normalized.");
        }
    }

    List<Map<String, Object>> rows() {
        return List.copyOf(rows);
    }

    boolean truncated() {
        return truncated;
    }

    static Object normalize(Object value) {
        return switch (value) {
            case null -> null;
            case Timestamp stamp -> stamp.toInstant().toString();
            case Date date -> date.toLocalDate().toString();
            case java.util.Date date -> date.toInstant().toString();
            case TemporalAccessor time -> time.toString();
            case Decimal128 number -> number.isFinite() ? number.bigDecimalValue() : null;
            case ObjectId objectId -> objectId.toHexString();
            case Double number -> Double.isFinite(number) ? number : null;
            case Float number -> Float.isFinite(number) ? number : null;
            case BigDecimal number -> number;
            case Boolean bool -> bool;
            case Number number -> number;
            case String text -> text;
            default -> null;
        };
    }
}
