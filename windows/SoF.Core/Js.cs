using System.Text.Json;
using System.Text.Json.Nodes;

namespace SoF.Core;

/// <summary>
/// Мелкие помощники над System.Text.Json: ядро SoF работает со «словарями», как и Kotlin-версия,
/// чтобы форматы на проводе совпадали байт в байт.
/// </summary>
public static class Js
{
    public static JsonObject Obj(params (string Key, object Value)[] pairs)
    {
        var obj = new JsonObject();
        foreach (var (key, value) in pairs) obj[key] = ToNode(value);
        return obj;
    }

    public static JsonNode ToNode(object value) => value switch
    {
        null => null,
        JsonNode node => node,
        string s => JsonValue.Create(s),
        bool b => JsonValue.Create(b),
        int i => JsonValue.Create((long)i),
        long l => JsonValue.Create(l),
        double d => JsonValue.Create(d),
        IEnumerable<string> list => new JsonArray(list.Select(x => (JsonNode)JsonValue.Create(x)).ToArray()),
        IEnumerable<object> list => new JsonArray(list.Select(ToNode).ToArray()),
        byte[] bytes => JsonValue.Create(Crypto.Hex(bytes)),
        _ => JsonValue.Create(value.ToString())
    };

    public static JsonObject Parse(string json)
    {
        var node = JsonNode.Parse(json);
        return node as JsonObject ?? new JsonObject();
    }

    public static string Dump(JsonNode node) => node?.ToJsonString() ?? "{}";

    public static string Str(this JsonObject obj, string key, string def = "")
    {
        var node = obj[key];
        if (node is null) return def;
        if (node is JsonValue value && value.TryGetValue<string>(out var s)) return s;
        return node.ToJsonString().Trim('"');
    }

    public static string OptStr(this JsonObject obj, string key) => obj[key] is null ? null : obj.Str(key);

    public static long Long(this JsonObject obj, string key, long def = 0)
    {
        var node = obj[key];
        if (node is null) return def;
        return long.TryParse(node.ToJsonString(), out var value) ? value : def;
    }

    public static int Int(this JsonObject obj, string key, int def = 0) => (int)obj.Long(key, def);

    public static bool Bool(this JsonObject obj, string key, bool def = false)
    {
        var node = obj[key];
        if (node is null) return def;
        return bool.TryParse(node.ToJsonString(), out var value) ? value : def;
    }

    public static List<string> StrList(this JsonObject obj, string key)
    {
        var result = new List<string>();
        if (obj[key] is JsonArray array)
        {
            foreach (var item in array)
            {
                var text = item is JsonValue value && value.TryGetValue<string>(out var s)
                    ? s
                    : item?.ToJsonString().Trim('"');
                if (!string.IsNullOrEmpty(text)) result.Add(text);
            }
        }
        return result;
    }

    public static List<string> StringArray(string json)
    {
        var result = new List<string>();
        try
        {
            if (JsonNode.Parse(json) is JsonArray array)
            {
                foreach (var item in array)
                {
                    if (item is JsonValue value && value.TryGetValue<string>(out var s)) result.Add(s);
                }
            }
        }
        catch (JsonException)
        {
            // некорректный JSON — пустой список
        }
        return result;
    }
}
