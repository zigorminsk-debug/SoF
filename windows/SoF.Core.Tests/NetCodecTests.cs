using System.Text;
using SoF.Core;
using Xunit;

namespace SoF.Core.Tests;

/// <summary>
/// Кодек бесплатных серверов: STUN (RFC 5389) и MQTT 3.1.1 — тот же набор проверок, что и на Android.
/// </summary>
public class NetCodecTests
{
    [Fact]
    public void StunBindingRequestHasMagicCookie()
    {
        var tx = Enumerable.Range(0, 12).Select(i => (byte)i).ToArray();
        var packet = Stun.BuildBindingRequest(tx);
        Assert.Equal(20, packet.Length);
        Assert.Equal(0x00, packet[0]);
        Assert.Equal(0x01, packet[1]);
        Assert.Equal(0x21, packet[4]);
        Assert.Equal(0x12, packet[5]);
        Assert.Equal(0xA4, packet[6]);
        Assert.Equal(0x42, packet[7]);
        Assert.Equal(tx, packet[8..20]);
    }

    [Fact]
    public void StunXorMappedAddressIsParsed()
    {
        var packet = Crypto.Unhex("0101000c2112a442010101010101010101010101002000080001e930ea12d545");
        var endpoint = Stun.ParseBindingResponse(packet, 41000);
        Assert.NotNull(endpoint);
        Assert.Equal("203.0.113.7", endpoint!.Host);
        Assert.Equal(51234, endpoint.Port);
        Assert.Equal(41000, endpoint.LocalPort);
    }

    [Fact]
    public void StunMappedAddressFallback()
    {
        var packet = Crypto.Unhex("0101000c2112a442020202020202020202020202000100080001c822cb007107");
        var endpoint = Stun.ParseBindingResponse(packet);
        Assert.NotNull(endpoint);
        Assert.Equal("203.0.113.7", endpoint!.Host);
        Assert.Equal(51234, endpoint.Port);
    }

    [Fact]
    public void StunRejectsGarbage()
    {
        Assert.Null(Stun.ParseBindingResponse(new byte[4]));
        Assert.Null(Stun.ParseBindingResponse(Crypto.Unhex("0100000c2112a442" + new string('0', 24))));
    }

    [Theory]
    [InlineData(0)]
    [InlineData(127)]
    [InlineData(128)]
    [InlineData(16383)]
    [InlineData(16384)]
    [InlineData(2097151)]
    public void MqttRemainingLengthRoundTrip(int value)
    {
        var encoded = MqttCodec.EncodeRemainingLength(value);
        using var stream = new MemoryStream(encoded);
        Assert.Equal(value, MqttCodec.ReadRemainingLength(stream));
    }

    [Fact]
    public void MqttConnectAndPublishFraming()
    {
        var connect = MqttCodec.EncodeConnect("sof-test", 60);
        using (var stream = new MemoryStream(connect))
        {
            var packet = MqttCodec.ReadPacket(stream);
            Assert.Equal(MqttCodec.Connect, packet.Type);
            Assert.Equal("MQTT", Encoding.ASCII.GetString(packet.Body, 2, 4));
            Assert.Equal(4, packet.Body[6]);
            Assert.Contains("sof-test", Encoding.ASCII.GetString(packet.Body));
        }

        var topic = "sof/v1/r/abcdef0123456789abcdef01";
        var payload = Enumerable.Range(0, 500).Select(i => (byte)(i % 97)).ToArray();
        var publish = MqttCodec.EncodePublish(topic, payload, 1, 7);
        using var pubStream = new MemoryStream(publish);
        var parsed = MqttCodec.ReadPacket(pubStream);
        Assert.Equal(MqttCodec.Publish, parsed.Type);
        var (parsedTopic, packetId, parsedPayload) = MqttCodec.ParsePublish(parsed);
        Assert.Equal(topic, parsedTopic);
        Assert.Equal(7, packetId);
        Assert.Equal(payload, parsedPayload);
    }

    [Fact]
    public void RendezvousTopicHidesNumber()
    {
        const string number = "SOF-ABCD-EFGH-JKMN-PQRS";
        var topic = Rendezvous.TopicFor(number);
        Assert.StartsWith("sof/v1/r/", topic);
        var digest = Crypto.Hex(Crypto.Sha256(Encoding.UTF8.GetBytes(number)));
        Assert.Equal("sof/v1/r/" + digest[..24], topic);
        Assert.DoesNotContain("ABCD", topic);
        Assert.Equal(topic, Rendezvous.TopicFor(number));
    }
}
