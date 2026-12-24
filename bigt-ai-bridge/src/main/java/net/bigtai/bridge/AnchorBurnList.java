package net.bigtai.bridge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.core.type.TypeReference;

import net.bigtai.utils.Json;

/**
 * Serializes the burn list stored on an {@code AnchorRecord.burnJson} column.
 * A single burn stays a JSON object for backward compatibility with existing
 * anchor rows; multiple burns (H3) are stored as a JSON array. Parsing accepts
 * both forms and never mutates the caller's list.
 */
public final class AnchorBurnList {

    private AnchorBurnList() {
    }

    public static String toJson(List<LayerAnchor.AnchorBurn> burns) {
        if (burns == null || burns.isEmpty()) {
            return null;
        }
        try {
            if (burns.size() == 1) {
                return burns.get(0).toJson();
            }
            return Json.jsonmapper().writeValueAsString(burns);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static List<LayerAnchor.AnchorBurn> parse(String json) throws IOException {
        if (json == null || json.trim().isEmpty()) {
            return new ArrayList<>();
        }
        String trimmed = json.trim();
        try {
            if (trimmed.startsWith("[")) {
                List<LayerAnchor.AnchorBurn> list = Json.jsonmapper().readValue(trimmed,
                        new TypeReference<List<LayerAnchor.AnchorBurn>>() { });
                return list == null ? new ArrayList<>() : new ArrayList<>(list);
            }
            List<LayerAnchor.AnchorBurn> one = new ArrayList<>();
            one.add(LayerAnchor.AnchorBurn.fromJson(trimmed));
            return one;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("Cannot parse anchor burn list from JSON", e);
        }
    }
}
