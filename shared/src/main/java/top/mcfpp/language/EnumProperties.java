package top.mcfpp.language;

import java.util.Map;

/** Read-only properties shared by all MCFPP enum values. */
public final class EnumProperties {
    private EnumProperties() {}
    public static final Map<String, String> TYPES = Map.of(
            "value", "int", "identifier", "string", "data", "nbt");

    public static String type(String name, String dataType) {
        return "data".equals(name) && dataType != null && !dataType.isBlank() ? dataType : TYPES.get(name);
    }

    public static Map<String, String> types(String dataType) {
        String data = type("data", dataType);
        return "nbt".equals(data) ? TYPES : Map.of("value", "int", "identifier", "string", "data", data);
    }
}
