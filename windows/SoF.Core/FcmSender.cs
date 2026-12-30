using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;

namespace SoF.Core;

/// <summary>
/// Отправка Google Push (FCM HTTP v1) прямо с устройства: JWT RS256 из service-account JSON,
/// обмен на access token, затем messages:send. Своего сервера у SoF нет — только Google.
/// </summary>
public sealed class FcmSender
{
    private const string TokenUrl = "https://oauth2.googleapis.com/token";
    private const string Scope = "https://www.googleapis.com/auth/firebase.messaging";

    private static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(25) };

    private readonly string _projectId;
    private readonly string _clientEmail;
    private readonly string _privateKeyPem;

    private string _accessToken;
    private DateTimeOffset _accessTokenExpiry = DateTimeOffset.MinValue;

    public bool IsConfigured { get; }

    public FcmSender(string serviceAccountJson)
    {
        try
        {
            var json = Js.Parse(serviceAccountJson);
            _projectId = json.Str("project_id");
            _clientEmail = json.Str("client_email");
            _privateKeyPem = json.Str("private_key");
            IsConfigured = !string.IsNullOrWhiteSpace(_projectId)
                && !string.IsNullOrWhiteSpace(_clientEmail)
                && _privateKeyPem.Contains("PRIVATE KEY", StringComparison.Ordinal);
            if (IsConfigured) Logx.I("push", $"service account загружен ({_clientEmail})");
        }
        catch (Exception e)
        {
            Logx.I("push", $"service account не разобран: {e.Message}");
            IsConfigured = false;
        }
    }

    /// <summary>Отправляет push-«стук». Возвращает true при HTTP 200.</summary>
    public bool SendKnock(string deviceToken, Dictionary<string, string> data)
    {
        if (!IsConfigured || string.IsNullOrWhiteSpace(deviceToken)) return false;
        try
        {
            var accessToken = GetAccessToken();
            if (accessToken is null) return false;

            var dataObject = new JsonObject();
            foreach (var (key, value) in data) dataObject[key] = value;

            var message = Js.Obj(
                ("message", Js.Obj(
                    ("token", deviceToken),
                    ("data", dataObject),
                    ("android", Js.Obj(("priority", "high"), ("ttl", "600s"))))));

            using var request = new HttpRequestMessage(
                HttpMethod.Post,
                $"https://fcm.googleapis.com/v1/projects/{_projectId}/messages:send");
            request.Headers.TryAddWithoutValidation("Authorization", "Bearer " + accessToken);
            request.Content = new StringContent(message.ToJsonString(), Encoding.UTF8, "application/json");
            using var response = Http.Send(request);
            var body = new StreamReader(response.Content.ReadAsStream()).ReadToEnd();
            if (!response.IsSuccessStatusCode)
            {
                Logx.I("push", $"FCM {(int)response.StatusCode}: {Trim(body)}");
                return false;
            }
            return true;
        }
        catch (Exception e)
        {
            Logx.I("push", $"FCM исключение: {e.Message}");
            return false;
        }
    }

    private string GetAccessToken()
    {
        if (_accessToken is not null && DateTimeOffset.UtcNow < _accessTokenExpiry) return _accessToken;
        try
        {
            var jwt = CreateJwt();
            using var content = new FormUrlEncodedContent(new[]
            {
                new KeyValuePair<string, string>("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer"),
                new KeyValuePair<string, string>("assertion", jwt)
            });
            using var response = Http.PostAsync(TokenUrl, content).GetAwaiter().GetResult();
            var body = new StreamReader(response.Content.ReadAsStream()).ReadToEnd();
            if (!response.IsSuccessStatusCode)
            {
                Logx.I("push", $"oauth {(int)response.StatusCode}: {Trim(body)}");
                return null;
            }
            var json = Js.Parse(body);
            _accessToken = json.Str("access_token");
            var expiresIn = json.Long("expires_in", 3600);
            _accessTokenExpiry = DateTimeOffset.UtcNow.AddSeconds(Math.Max(60, expiresIn - 60));
            return _accessToken;
        }
        catch (Exception e)
        {
            Logx.I("push", $"oauth исключение: {e.Message}");
            return null;
        }
    }

    private string CreateJwt()
    {
        var now = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
        var header = Js.Dump(Js.Obj(("alg", "RS256"), ("typ", "JWT")));
        var claims = Js.Dump(Js.Obj(
            ("iss", _clientEmail),
            ("scope", Scope),
            ("aud", TokenUrl),
            ("iat", now),
            ("exp", now + 3600)));
        var signingInput = Crypto.B64Url(Encoding.UTF8.GetBytes(header)) + "." +
                           Crypto.B64Url(Encoding.UTF8.GetBytes(claims));
        using var rsa = RSA.Create();
        rsa.ImportFromPem(_privateKeyPem);
        var signature = rsa.SignData(Encoding.UTF8.GetBytes(signingInput), HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        return signingInput + "." + Crypto.B64Url(signature);
    }

    private static string Trim(string text) => text is { Length: > 200 } ? text[..200] : text;
}
