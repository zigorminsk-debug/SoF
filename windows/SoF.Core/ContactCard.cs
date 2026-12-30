using System.Text;
using System.Text.Json.Nodes;

namespace SoF.Core;

/// <summary>
/// Карточка контакта — как передать свой номер, ключ, push-токен и точки входа другому абоненту.
/// Содержит только публичные данные.
/// </summary>
public sealed class ContactCard
{
    public string Number { get; init; }
    public byte[] PublicKey { get; init; }
    public string Name { get; init; }
    public string FcmToken { get; init; }
    public List<string> Endpoints { get; init; } = new();

    public static ContactCard Of(Identity identity, string name, string fcmToken, IEnumerable<string> endpoints) =>
        new()
        {
            Number = identity.Number,
            PublicKey = identity.PublicBytes,
            Name = name,
            FcmToken = fcmToken ?? string.Empty,
            Endpoints = endpoints?.Where(e => !string.IsNullOrWhiteSpace(e)).ToList() ?? new List<string>()
        };

    public string Encode()
    {
        var json = Js.Dump(Js.Obj(
            ("v", 1),
            ("number", Number),
            ("idPub", Crypto.Hex(PublicKey)),
            ("name", Name),
            ("fcm", FcmToken),
            ("ep", new JsonArray(Endpoints.Select(e => (JsonNode)JsonValue.Create(e)).ToArray()))));
        return "SOF1:" + Crypto.B64Url(Encoding.UTF8.GetBytes(json));
    }

    public static ContactCard Decode(string text)
    {
        var trimmed = (text ?? string.Empty).Trim().Replace("\n", string.Empty).Replace(" ", string.Empty);
        if (!trimmed.StartsWith("SOF1:", StringComparison.Ordinal)) return null;
        try
        {
            var json = Js.Parse(Encoding.UTF8.GetString(Crypto.UnB64Url(trimmed["SOF1:".Length..])));
            var pub = Crypto.Unhex(json.Str("idPub"));
            if (pub.Length != 65) return null;
            var derived = Identity.NumberFor(pub);
            var declared = json.Str("number");
            if (!string.IsNullOrEmpty(declared) && declared != derived) return null;
            return new ContactCard
            {
                Number = derived,
                PublicKey = pub,
                Name = string.IsNullOrEmpty(json.Str("name")) ? derived : json.Str("name"),
                FcmToken = json.Str("fcm"),
                Endpoints = json.StrList("ep")
            };
        }
        catch (Exception)
        {
            return null;
        }
    }
}
