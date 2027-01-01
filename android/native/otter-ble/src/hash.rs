//! WebSocket 握手要用的两个小算法（RFC 6455：应答键 = base64(sha1(客户端键 + 固定串))）。
//! 不值得为它们再引依赖，就照标准写在这里。

pub fn sha1(data: &[u8]) -> [u8; 20] {
    let mut hash: [u32; 5] = [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0];
    let mut message = data.to_vec();
    message.push(0x80);
    while message.len() % 64 != 56 { message.push(0) }
    message.extend_from_slice(&((data.len() as u64) * 8).to_be_bytes());
    for block in message.chunks(64) {
        let mut words = [0u32; 80];
        for (i, word) in words.iter_mut().take(16).enumerate() {
            *word = u32::from_be_bytes([block[4 * i], block[4 * i + 1], block[4 * i + 2], block[4 * i + 3]]);
        }
        for i in 16..80 { words[i] = (words[i - 3] ^ words[i - 8] ^ words[i - 14] ^ words[i - 16]).rotate_left(1) }
        let [mut a, mut b, mut c, mut d, mut e] = hash;
        for (i, &word) in words.iter().enumerate() {
            let (mix, constant) = match i {
                0..=19 => ((b & c) | (!b & d), 0x5A827999),
                20..=39 => (b ^ c ^ d, 0x6ED9EBA1),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDC),
                _ => (b ^ c ^ d, 0xCA62C1D6),
            };
            let next = a.rotate_left(5).wrapping_add(mix).wrapping_add(e).wrapping_add(constant).wrapping_add(word);
            e = d; d = c; c = b.rotate_left(30); b = a; a = next;
        }
        for (slot, value) in hash.iter_mut().zip([a, b, c, d, e]) { *slot = slot.wrapping_add(value) }
    }
    let mut out = [0u8; 20];
    for (i, word) in hash.iter().enumerate() { out[4 * i..4 * i + 4].copy_from_slice(&word.to_be_bytes()) }
    out
}

pub fn base64(data: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity(data.len().div_ceil(3) * 4);
    for block in data.chunks(3) {
        let packed = (u32::from(block[0]) << 16) | (u32::from(*block.get(1).unwrap_or(&0)) << 8)
            | u32::from(*block.get(2).unwrap_or(&0));
        out.push(TABLE[(packed >> 18 & 63) as usize] as char);
        out.push(TABLE[(packed >> 12 & 63) as usize] as char);
        out.push(if block.len() > 1 { TABLE[(packed >> 6 & 63) as usize] as char } else { '=' });
        out.push(if block.len() > 2 { TABLE[(packed & 63) as usize] as char } else { '=' });
    }
    out
}
