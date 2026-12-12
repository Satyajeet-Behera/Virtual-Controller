namespace BondPad.Protocol;

/// <summary>
/// Standard IEEE 802.3 CRC32 (polynomial 0xEDB88320), bit-exact with java.util.zip.CRC32 on Android.
/// </summary>
public static class Crc32
{
    private static readonly uint[] Table = BuildTable();

    private static uint[] BuildTable()
    {
        var table = new uint[256];
        const uint poly = 0xEDB88320u;
        for (uint i = 0; i < 256; i++)
        {
            uint crc = i;
            for (int bit = 0; bit < 8; bit++)
            {
                crc = (crc & 1u) != 0 ? (crc >> 1) ^ poly : crc >> 1;
            }
            table[i] = crc;
        }
        return table;
    }

    public static uint Compute(ReadOnlySpan<byte> data)
    {
        uint crc = 0xFFFFFFFFu;
        for (int i = 0; i < data.Length; i++)
        {
            crc = Table[(crc ^ data[i]) & 0xFFu] ^ (crc >> 8);
        }
        return ~crc;
    }

    public static uint Compute(ReadOnlySpan<byte> header, ReadOnlySpan<byte> payload)
    {
        uint crc = 0xFFFFFFFFu;
        for (int i = 0; i < header.Length; i++)
        {
            crc = Table[(crc ^ header[i]) & 0xFFu] ^ (crc >> 8);
        }
        for (int i = 0; i < payload.Length; i++)
        {
            crc = Table[(crc ^ payload[i]) & 0xFFu] ^ (crc >> 8);
        }
        return ~crc;
    }
}
