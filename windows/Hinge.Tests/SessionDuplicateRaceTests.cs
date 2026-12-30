using System.Net;
using Hinge.Core;

namespace Hinge.Tests;

/// <summary>Regression for simultaneous reverse/outbound handshakes.
/// If the preferred-direction socket does not exist, two callbacks used to
/// keep themselves and dispose one another, leaving no ready connection.</summary>
public sealed class SessionDuplicateRaceTests
{
    [Fact]
    public async Task CompetingInboundConnectionsWithSameDeviceIdKeepOneHealthyWinner()
    {
        for (var attempt = 0; attempt < 4; attempt++)
        {
            var root = Path.Combine(Path.GetTempPath(),
                "hinge-dedup-" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(root);
            try
            {
                var trust = new TrustStore(Path.Combine(root, "trust.json"));
                using var desktop = new SessionManager(
                    new DeviceIdentity { DeviceId = "a-desktop", Name = "PC" },
                    trust, 0);
                desktop.StartListener();
                using var phone1 = new SessionManager(
                    new DeviceIdentity { DeviceId = "z-phone", Name = "Phone" },
                    trust, 0);
                using var phone2 = new SessionManager(
                    new DeviceIdentity { DeviceId = "z-phone", Name = "Phone" },
                    trust, 0);

                // Both sockets arrive from Android. The PC prefers outbound
                // here (a-desktop < z-phone), so neither has the preferred
                // direction; the stable fallback must still keep one.
                var attempts = await Task.WhenAll(
                    phone1.ConnectToPeerAsync(IPAddress.Loopback, desktop.ListeningPort),
                    phone2.ConnectToPeerAsync(IPAddress.Loopback, desktop.ListeningPort));
                using var linkA = attempts[0];
                using var linkB = attempts[1];

                var timeout = DateTime.UtcNow.AddSeconds(4);
                while (desktop.ConnectionForDevice("z-phone") is null &&
                       DateTime.UtcNow < timeout)
                    await Task.Delay(20);

                await Task.Delay(350);
                var healthy = desktop.ActiveConnections
                    .Where(c => c.IsSessionReady && c.RemoteDeviceId == "z-phone")
                    .ToArray();
                Assert.Single(healthy);
                var winner = healthy[0];
                await Task.Delay(250);
                Assert.Same(winner, desktop.ConnectionForDevice("z-phone"));
                Assert.True(winner.IsSessionReady);
            }
            finally
            {
                Directory.Delete(root, recursive: true);
            }
        }
    }

    [Fact]
    public async Task RemoveDuplicateConnections_NewerSocketReplacesStaleOlderSocket()
    {
        var root = Path.Combine(Path.GetTempPath(), "hinge-fresh-dedup-" + Guid.NewGuid().ToString("N"));
        Directory.CreateDirectory(root);
        try
        {
            var trust = new TrustStore(Path.Combine(root, "trust.json"));
            using var phone = new SessionManager(new DeviceIdentity { DeviceId = "a-phone", Name = "Phone" }, trust, 0);
            using var desktop = new SessionManager(new DeviceIdentity { DeviceId = "z-desktop", Name = "PC" }, trust, 0);
            desktop.StartListener();
            phone.StartListener();

            // Canonical direction here is phone -> desktop (a-phone < z-desktop).
            using var staleClient = await phone.ConnectToPeerAsync(IPAddress.Loopback, desktop.ListeningPort);
            var deadline = DateTime.UtcNow.AddSeconds(5);
            while (desktop.ConnectionForDevice("a-phone") == null && DateTime.UtcNow < deadline)
                await Task.Delay(20);
            var staleServerConn = desktop.ConnectionForDevice("a-phone")!;
            Assert.NotNull(staleServerConn);

            // Backdate staleServerConn by 10 seconds to simulate an old 2.4G zombie socket.
            var createdField = typeof(SessionConnection).GetField("<CreatedAtTicks>k__BackingField",
                System.Reflection.BindingFlags.Instance | System.Reflection.BindingFlags.NonPublic);
            createdField?.SetValue(staleServerConn, System.Diagnostics.Stopwatch.GetTimestamp() - System.Diagnostics.Stopwatch.Frequency * 10);

            using var freshClient = await phone.ConnectToPeerAsync(IPAddress.Loopback, desktop.ListeningPort);
            deadline = DateTime.UtcNow.AddSeconds(5);
            while ((desktop.ConnectionForDevice("a-phone") == null ||
                    ReferenceEquals(desktop.ConnectionForDevice("a-phone"), staleServerConn)) &&
                   DateTime.UtcNow < deadline)
                await Task.Delay(20);

            var winner = desktop.ConnectionForDevice("a-phone");
            Assert.NotNull(winner);
            Assert.NotSame(staleServerConn, winner);
            Assert.Equal(SessionState.Disconnected, staleServerConn.State);
            Assert.True(winner!.IsSessionReady);
        }
        finally
        {
            Directory.Delete(root, recursive: true);
        }
    }
}
