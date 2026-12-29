package com.jinyule.mirror.sender;
import java.util.*;
class ScanTrace extends ScanRangeSim {
    final ReferenceSim old = new ReferenceSim();
    final ReferenceDecoder oldDecoder = new ReferenceDecoder();
    final QrFrameDecoder updated = new QrFrameDecoder();
    final Random noise;
    static int count;
    ScanTrace(int meters, int seed) {
        noise = new Random(seed * 1000L + meters * 10);
        ReferenceSim.Hold.random(noise);
    }
    @Override byte[] frame(Setup s, Hold h, double ppt, double zoom, double x, double y, Random r) {
        ReferenceSim.Hold before = new ReferenceSim.Hold();
        before.ox=h.ox; before.oy=h.oy; before.rot=h.rot;
        before.keyX=h.keyX; before.keyY=h.keyY; before.gain=h.gain;
        ReferenceSim.Setup base = new ReferenceSim.Setup();
        base.ss=s.ss;
        byte[] a=old.frame(base,before,ppt,zoom,x,y,noise);
        byte[] b=super.frame(s,h,ppt,zoom,x,y,r);
        int bad=Arrays.mismatch(a,b);
        if(bad!=-1) throw new AssertionError("pixel "+bad);
        ReferenceDecoder.Outcome u=oldDecoder.decode(a,W,W,H);
        QrFrameDecoder.Outcome v=updated.decode(b,W,W,H);
        if(!Objects.equals(u.text,v.text) || !Objects.equals(u.pass,v.pass) || u.finders!=v.finders ||
            u.cx!=v.cx || u.cy!=v.cy || u.modulePx!=v.modulePx) throw new AssertionError("frame "+count);
        ++count;
        return b;
    }
    public static void main(String[] args){
        for(int m=3;m<=6;m++) for(int seed=1;seed<=6;seed++){
            Setup s=new Setup(); s.seed=seed;
            Stat st=new ScanTrace(m,seed).run(s,m,Mode.ZOOM,1);
            System.out.printf("%dm seed %d hitFrame %d zoom %d%n",m,seed,st.frameSum,st.zoomed);
        }
        System.out.println("equal frames="+count+" pixels="+((long)count*W*H));
    }
}
