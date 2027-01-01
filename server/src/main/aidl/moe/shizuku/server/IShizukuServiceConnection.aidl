// Adapted from RikkaApps/Shizuku-API (MIT License). See NOTICE.
package moe.shizuku.server;

interface IShizukuServiceConnection {

    oneway void connected(IBinder service);

    oneway void died();
}
