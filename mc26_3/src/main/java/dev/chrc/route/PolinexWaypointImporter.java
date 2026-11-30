package dev.chrc.route;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;

public final class PolinexWaypointImporter {
    private PolinexWaypointImporter() {}

    public static ImportResult fromClipboard(String raw) {
        if (raw == null || raw.isBlank()) {
            return ImportResult.error("Clipboard is empty.");
        }

        String input = raw.trim();
        if (input.startsWith("\uFEFF")) {
            input = input.substring(1).trim();
        }

        try {
            JsonElement root = JsonParser.parseString(input);
            JsonArray nodes = extractNodeArray(root);
            if (nodes == null) {
                return ImportResult.error("Clipboard is not a valid Polinex route JSON array.");
            }

            List<ChrcWaypoint> waypoints = new ArrayList<>();
            for (JsonElement element : nodes) {
                int[] coords = parseCoords(element);
                if (coords == null) continue;

                int index = waypoints.size() + 1;
                waypoints.add(new ChrcWaypoint("Waypoint " + index, coords[0], coords[1], coords[2]));
            }

            if (waypoints.isEmpty()) {
                return ImportResult.error("No valid Polinex waypoints were found.");
            }

            ChrcRoute route = new ChrcRoute();
            route.name = "Imported Polinex Route";
            route.waypoints.addAll(waypoints);
            route.normalize();
            return ImportResult.success(route, 1);
        } catch (Exception e) {
            return ImportResult.error("Invalid Polinex waypoint data: " + e.getClass().getSimpleName());
        }
    }

    private static JsonArray extractNodeArray(JsonElement root) {
        if (root == null || root.isJsonNull()) return null;
        if (root.isJsonArray()) return root.getAsJsonArray();
        if (root.isJsonObject()) {
            JsonObject obj = root.getAsJsonObject();
            for (String key : List.of("waypoints", "route", "nodes", "points")) {
                if (obj.has(key) && obj.get(key).isJsonArray()) {
                    return obj.getAsJsonArray(key);
                }
            }
        }
        return null;
    }

    private static int[] parseCoords(JsonElement element) {
        if (element == null || !element.isJsonObject()) return null;
        JsonObject obj = element.getAsJsonObject();
        Integer x = parseCoord(obj.get("x"));
        Integer y = parseCoord(obj.get("y"));
        Integer z = parseCoord(obj.get("z"));
        if (x == null || y == null || z == null) return null;
        return new int[]{x, y, z};
    }

    private static Integer parseCoord(JsonElement element) {
        if (element == null || !element.isJsonPrimitive()) return null;
        try {
            if (element.getAsJsonPrimitive().isNumber()) {
                return (int) Math.floor(element.getAsDouble());
            }
            if (element.getAsJsonPrimitive().isString()) {
                return (int) Math.floor(Double.parseDouble(element.getAsString().trim()));
            }
        } catch (NumberFormatException ignored) {
            return null;
        }
        return null;
    }

    public record ImportResult(boolean success, ChrcRoute route, int groups, String error) {
        public static ImportResult success(ChrcRoute route, int groups) {
            return new ImportResult(true, route, groups, null);
        }

        public static ImportResult error(String message) {
            return new ImportResult(false, null, 0, message);
        }
    }
}
