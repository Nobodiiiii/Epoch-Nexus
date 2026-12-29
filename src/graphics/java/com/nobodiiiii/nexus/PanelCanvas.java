package com.nobodiiiii.nexus;

/** Content only. The screen and its controls are rendered by Minecraft. */
interface PanelCanvas {
    int WHITE = 0xffffffff, SOFT = 0xffcccccc, MINT = 0xff71ebbc,
        LILAC = 0xffdaa1ff, GOLD = 0xffffd36a, RED = 0xffffa28c;

    void text(String text, int centerX, int y, int width, int color);
    void icon(String name, int x, int y, int size);
    void map(int[] pixels, int x, int y, int size, int chunks);
    void fill(int x1, int y1, int x2, int y2, int color);
}
