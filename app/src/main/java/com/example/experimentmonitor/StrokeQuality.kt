package com.example.experimentmonitor

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Geometric evidence for a display, not an OCR reading. All percentages use the lit core. */
internal data class StrokeQuality(
    val width: Int, val height: Int, val lit: Int, val greenLit: Int,
    val clippedRatio: Double, val whiteRatio: Double,
    val pieces: Int, val holes: Int, val dot: Boolean,
    val edge: Double, val rows: Int, val cols: Int, val level: Int
) {
    val density get() = lit.toDouble() / max(1,width * height)
    val distinct get() = holes > 0 || pieces >= 2
    val usable get() = width >= 12 && height >= 6 && greenLit >= 8 &&
        density in 0.024..0.81 && distinct && whiteRatio < .20
    // An expanded halo is not evidence of the expected dimensions of the digits.
    // Green clipping alone may still leave intact (and useful) segment boundaries.
    val canGuide get() = usable && whiteRatio < .08 && density <= .72 && level >= 125

    // A dimmer frame often splits a connected number into multiple components.
    // A split or a possible decimal is weak evidence, not an exposure target.
    val score get() = 22 * edge +
        4 * min(1.0, pieces / 3.0) + 12 * min(1.0, holes / 4.0) +
        (if (dot) 2.0 else 0.0) - 40 * clippedRatio - 26 * whiteRatio -
        12 * ((density - .64)/.26).coerceIn(0.0,1.0) - 2 * (pieces-22).coerceIn(0,10)

    fun keepsShapeOf(ref: StrokeQuality): Boolean {
        if (!usable) return false
        if (!ref.canGuide) return true
        if (width < ref.width*.60 || height < ref.height*.54 || lit < ref.lit*.25) return false
        fun retained(now: Int, was: Int): Boolean {
            // Tolerate a one-bin shift as the handset settles.
            val padded = now or (now shl 1) or (now ushr 1)
            return Integer.bitCount(padded and was)*3 >= Integer.bitCount(was)*2
        }
        return retained(cols,ref.cols) && retained(rows,ref.rows)
    }

    companion object {
        val EMPTY = StrokeQuality(0,0,0,0,0.0,0.0,0,0,false,0.0,0,0,0)
        fun inspect(pixels:IntArray, w:Int, peak:Int): StrokeQuality {
            val h = pixels.size/w
            val minG = max(56,(peak*.65).toInt())
            val light = IntArray(pixels.size)
            val mask = BooleanArray(pixels.size)
            val core = IntArray(256)
            var count=0; var saturated=0; var white=0; var green=0
            var l=w; var r=0; var t=h; var b=0
            val xc=IntArray(16); val yc=IntArray(10)
            for(i in pixels.indices) {
                val c=pixels[i]
                val g=(c ushr 8) and 255
                val v=max(c and 255, (c ushr 16) and 255)
                val isGreen=g-v >= max(18, g/8)
                // Include white-hot cores, but ignore ordinary neutral grey background.
                val hot=g>=244 && v>=219
                if (!isGreen && !hot) continue
                light[i]=g
                if(g<minG) continue
                val x=i%w; val y=i/w
                l=min(l,x); r=max(r,x); t=min(t,y); b=max(b,y)
                mask[i]=true; count++; core[g]++
                if(isGreen)green++
                if(g>=250)saturated++
                if(hot)white++
                xc[x*16/w]++; yc[y*10/h]++
            }
            if (count<4) return EMPTY
            // 75th percentile of the lit strokes only. Black margins do not dilute it.
            var level=0
            var remaining=(3*count+3)/4
            while (remaining > core[level]) {
                remaining -= core[level]
                level++
            }
            val bw=r-l+1; val bh=b-t+1
            val minArea=max(2,count/1400)
            fun occupied(a:IntArray):Int {
                var bins=0
                for(i in a.indices) if(a[i]>=minArea) bins=bins or (1 shl i)
                return bins
            }
            var energy=0.0; var magnitude=0.0
            for(y in max(1,t-1)..min(h-2,b+1)) for(x in max(1,l-1)..min(w-2,r+1)) {
                val i=y*w+x
                val dx=light[i-w+1]+2*light[i+1]+light[i+w+1]-light[i-w-1]-2*light[i-1]-light[i+w-1]
                val dy=light[i+w-1]+2*light[i+w]+light[i+w+1]-light[i-w-1]-2*light[i-w]-light[i-w+1]
                val d2=(dx*dx+dy*dy).toDouble()
                energy+=d2; magnitude+=sqrt(d2)
            }
            // Flood fill bright strokes and enclosed dark gaps in the bounding rectangle.
            val queue=IntArray(bw*bh)
            val visited=BooleanArray(pixels.size)
            var pieces=0; var holes=0; var dot=false
            for(y in t..b) for(x in l..r) {
                val start=y*w+x
                if(visited[start])continue
                val on=mask[start]
                var head=0; var tail=1
                var x0=x; var x1=x; var y0=y; var y1=y
                visited[start]=true;queue[0]=start
                fun add(i:Int) {
                    if(!visited[i] && mask[i]==on) {
                        visited[i]=true;queue[tail++]=i
                    }
                }
                while(head<tail) {
                    val i=queue[head++]; val u=i%w; val v=i/w
                    x0=min(u,x0);x1=max(u,x1);y0=min(v,y0);y1=max(v,y1)
                    if(u>l)add(i-1)
                    if(u<r)add(i+1)
                    if(v>t)add(i-w)
                    if(v<b)add(i+w)
                }
                if(tail<minArea)continue
                val dx=x1-x0+1; val dy=y1-y0+1
                if(on) {
                    val small = dx<=max(3,bh/5) && dy<=max(3,bh/5)
                    val compact = min(dx,dy)*2 >= max(dx,dy) && tail >= dx*dy*.46
                    if(small && compact && y0>t+bh*.66 && x0>l+bw*.18 && x1<r && tail>=3) dot=true
                    else if(tail>=max(3,count/180))pieces++
                } else if(x0>l && x1<r && y0>t && y1<b && dx>=2 && dy>=2 &&
                    tail>=max(4,bw*bh/1300)) holes++
            }
            return StrokeQuality(bw,bh,count,green,saturated.toDouble()/count,white.toDouble()/count,
                pieces,holes,dot,(energy/max(1.0,magnitude*4*peak)).coerceIn(0.0,1.0),
                occupied(yc),occupied(xc),level)
        }
    }
}
