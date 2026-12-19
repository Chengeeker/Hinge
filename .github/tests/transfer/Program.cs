// Run by nearby.py against the test AVD only. Use the desktop transfer engine on
// the hosted runner, without starting an app listener or touching a real profile.
using System.Net;
using System.Net.Sockets;
using System.Threading.Channels;
using Hinge.Core;

using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(100));
var token = timeout.Token;
using var socket = new TcpClient(AddressFamily.InterNetwork);
await socket.ConnectAsync(IPAddress.Loopback, int.Parse(args[0]), token);
using var session = new SessionConnection(socket,
    new DeviceIdentity { DeviceId = Guid.NewGuid().ToString(), Name = "测试电脑" },
    isOutbound: true, manualConnect: true);
var directory = Directory.CreateTempSubdirectory("hinge-transfer-").FullName;
using var transfer = new TransferManager(directory);
var inbox = Channel.CreateUnbounded<ProtocolFrame>();
session.FrameReceived += (_, frame) => inbox.Writer.TryWrite(frame);
string? received = null;
transfer.FileReceived += (_, path) => received = path;
session.Start();
while (!session.IsSessionReady)
    await Task.Delay(50, token);
if (session.PeerInfo?.Platform != "android" ||
    session.PeerInfo.Capabilities?.Contains("file-save-result-v1") != true ||
    !session.PeerInfo.Capabilities.Contains("file-conflict-choice-v1"))
    throw new InvalidDataException("Expected the Android save and conflict capabilities.");

while (received == null)
    await transfer.HandleIncomingFrameAsync(session, await inbox.Reader.ReadAsync(token));
if (await File.ReadAllTextAsync(received, token) != "hinge-to-desktop")
    throw new InvalidDataException("Unexpected phone file.");
Console.WriteLine("Verified Android to desktop. Returning same-name files.");

var path = Path.Combine(directory, "from-desktop.txt");
const string folder = "Download/Hinge/Test";
var batch = Guid.NewGuid().ToString();
async Task Send(string sample, string? target = null, bool ask = false, string? replace = null)
{
    await File.WriteAllTextAsync(path, sample, token);
    await transfer.SendFileAsync(session, path, cancellationToken: token, precomputeHash: false,
        destinationPath: target, askIfExists: ask, replaceToken: replace, batchId: batch);
}

async Task<string> ConfirmConflict(string sample)
{
    try { await Send(sample, folder, ask: true); }
    catch (DestinationConflictException conflict) { return conflict.Token; }
    throw new InvalidDataException("File was sent without the expected conflict prompt.");
}

// Give the phone time to show the acknowledged send before incoming-file prompts.
await Task.Delay(4000, token);
await Send("ordinary-one");
await Send("ordinary-two");
batch = Guid.NewGuid().ToString();
await Send("original", folder);
await ConfirmConflict("skip");
await ConfirmConflict("keep");
await Send("keep", folder);
var choice = await ConfirmConflict("replace");
await Send("replace", folder, replace: choice);
Console.WriteLine("Verified desktop save receipts and explicit conflict choices.");
