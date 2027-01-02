package com.hinge.office

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

// Coordinates are logical pixels, matching the preserved touchpad calibration.
class TouchpadGesture(private val move:(Int,Int)->Unit,private val wheel:(Int)->Unit,private val click:(Int)->Unit,private val hold:(Boolean)->Unit){
    var sensitivity=3f
    var naturalScroll=false
    private val points=linkedMapOf<Int,Pair<Float,Float>>()
    private val starts=mutableMapOf<Int,Pair<Float,Float>>()
    private var multi=false;private var tapCandidate=false;private var moved=false;private var dragging=false
    private var scrollActive=false
    private var button=0;private var lastTap:Long?=null;private var lastPosition:Pair<Float,Float>?=null
    private var startCentroid:Pair<Float,Float>?=null
    private var centroid:Pair<Float,Float>?=null
    private var fractionWheel=0f
    private fun center():Pair<Float,Float>?=points.values.take(2).takeIf{it.size==2}?.let{(it[0].first+it[1].first)/2 to (it[0].second+it[1].second)/2}
    fun down(id:Int,x:Float,y:Float,time:Long,rightHalf:Boolean){
        points[id]=x to y;starts[id]=x to y
        if(points.size==1){button=if(rightHalf)1 else 0;moved=false
            if(button==0&&lastTap?.let{time-it<330}==true&&lastPosition?.let{hypot(x-it.first,y-it.second)<32}==true){hold(true);dragging=true;lastTap=null;lastPosition=null}
        }else if(points.size==2){release();multi=true;tapCandidate=!moved;scrollActive=false;fractionWheel=0f;centroid=center();startCentroid=centroid;lastTap=null;lastPosition=null}else tapCandidate=false
    }
    fun move(id:Int,x:Float,y:Float)=move(listOf(Triple(id,x,y)))
    fun move(positions:List<Triple<Int,Float,Float>>){
        val previousPrimary=points.entries.firstOrNull()
        var updatedPrimary:Pair<Int,Pair<Float,Float>>?=null
        for((id,x,y) in positions){
            if(id !in points)continue
            val pair=x to y
            points[id]=pair
            if(previousPrimary!=null&&id==previousPrimary.key)updatedPrimary=id to pair
        }
        if(points.size==1&&!multi){
            val first=previousPrimary?:return
            val current=updatedPrimary?:(first.key to (points[first.key]?:return))
            starts[current.first]?.let{if(hypot(current.second.first-it.first,current.second.second-it.second)>8)moved=true}
            val dx=((current.second.first-first.value.first)*sensitivity).roundToInt()
            val dy=((current.second.second-first.value.second)*sensitivity).roundToInt()
            if(dx!=0||dy!=0)move(dx,dy)
        }else if(multi&&points.size>=2){
            val now=center()?:return
            val origin=startCentroid?:now
            val previous=centroid?:now
            if(!scrollActive){
                val anyMoved=points.entries.take(2).any{(id,pos)->starts[id]?.let{hypot(pos.first-it.first,pos.second-it.second)>8}==true}
                if(anyMoved||hypot(now.first-origin.first,now.second-origin.second)>8){
                    tapCandidate=false
                    scrollActive=true
                    emitWheel(now.second-origin.second)
                }
            }else{
                emitWheel(now.second-previous.second)
            }
            centroid=now
        }
    }
    private fun emitWheel(dy:Float){
        // Win32 MOUSEEVENTF_WHEEL: negative delta scrolls down (page content moves up).
        // Windows logic (naturalScroll=false): swipe down (dy>0) -> negative delta (scroll down).
        // Mac logic (naturalScroll=true): swipe up (dy<0) -> negative delta (content follows finger).
        val signedDy=if(naturalScroll)dy else -dy
        fractionWheel+=signedDy*(5f*(sensitivity/3f))
        if(abs(fractionWheel)>=1f){
            val delta=fractionWheel.toInt()
            if(delta!=0){
                wheel(delta)
                fractionWheel-=delta
            }
        }
    }
    fun up(id:Int,x:Float,y:Float,time:Long){
        if(points.remove(id)==null)return;starts.remove(id);if(points.isNotEmpty())return
        if(multi){if(tapCandidate)click(1)}else if(dragging)release()else if(!moved){click(button);lastTap=if(button==0)time else null;lastPosition=if(button==0)x to y else null}else{lastTap=null;lastPosition=null}
        multi=false;tapCandidate=false;scrollActive=false;startCentroid=null;centroid=null;fractionWheel=0f;moved=false
    }
    private fun release(){if(dragging){hold(false);dragging=false}}
    fun cancel(){points.clear();starts.clear();multi=false;tapCandidate=false;scrollActive=false;startCentroid=null;centroid=null;fractionWheel=0f;moved=false;lastTap=null;lastPosition=null;release()}
}
