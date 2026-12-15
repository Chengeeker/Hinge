using System.Buffers.Binary;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text.Json.Serialization;

namespace Hinge.Core;

/// <summary>Optional hint for a previously authorized phone. This does not test firmware support.</summary>
internal sealed record DesktopWakeTarget(
    [property: JsonPropertyName("mac")] string Mac,
    [property: JsonPropertyName("address")] string Address,
    [property: JsonPropertyName("prefixLength")] int PrefixLength)
{
    internal static DesktopWakeTarget? Resolve(TcpClient client)
    {
        try
        {
            if (client.Client.LocalEndPoint is not IPEndPoint local ||
                client.Client.RemoteEndPoint is not IPEndPoint remote) return null;
            IPAddress host = Normalize(local.Address), phone = Normalize(remote.Address);
            if (!NetworkInterfaceHelper.IsPrivateIPv4(host) || !NetworkInterfaceHelper.IsPrivateIPv4(phone) ||
                host.Equals(phone)) return null;

            // Match the actual TLS socket, never the first adapter or a cached discovery address.
            foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (NetworkInterfaceHelper.IsVirtualOrVpnInterface(nic) ||
                    nic.NetworkInterfaceType is not (NetworkInterfaceType.Ethernet or NetworkInterfaceType.GigabitEthernet
                        or NetworkInterfaceType.FastEthernetFx or NetworkInterfaceType.FastEthernetT)) continue;
                var unicast = nic.GetIPProperties().UnicastAddresses.FirstOrDefault(info => info.Address.Equals(host));
                if (unicast != null)
                    return Create(host, phone, unicast.PrefixLength, nic.GetPhysicalAddress().GetAddressBytes());
            }
        }
        catch (Exception e) when (e is NetworkInformationException or SocketException or InvalidOperationException
            or NotSupportedException or ArgumentException)
        {
            // A disappearing adapter must not prevent desktop sharing.
        }
        return null;
    }

    private static IPAddress Normalize(IPAddress address) =>
        address.IsIPv4MappedToIPv6 ? address.MapToIPv4() : address;

    internal static DesktopWakeTarget? Create(IPAddress host, IPAddress phone, int prefix, byte[] mac)
    {
        if (!NetworkInterfaceHelper.IsPrivateIPv4(host) || !NetworkInterfaceHelper.IsPrivateIPv4(phone) || host.Equals(phone) ||
            mac.Length != 6 || (mac[0] & 1) != 0 || mac.All(b => b == 0)) return null;
        byte[] address = host.GetAddressBytes();
        int minimum = address[0] switch { 10 => 8, 172 => 12, _ => 16 };
        if (prefix < minimum || prefix > 30) return null;
        uint mask = uint.MaxValue << (32 - prefix);
        uint local = BinaryPrimitives.ReadUInt32BigEndian(address);
        uint peer = BinaryPrimitives.ReadUInt32BigEndian(phone.GetAddressBytes());
        uint network = local & mask, broadcast = network | ~mask;
        if (local == network || local == broadcast || peer <= network || peer >= broadcast) return null;
        return new(BitConverter.ToString(mac).Replace('-', ':'), host.ToString(), prefix);
    }
}
