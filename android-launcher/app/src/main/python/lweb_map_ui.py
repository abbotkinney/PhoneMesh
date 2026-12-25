HTML = r'''<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>LWeb Node Map</title>
<style>
:root{color-scheme:dark;font:15px system-ui,sans-serif;background:#101820;color:#e9f0f4}body{margin:0;padding:20px;max-width:1100px;margin-inline:auto}header{display:flex;justify-content:space-between;gap:16px;align-items:center;flex-wrap:wrap}h1{font-size:1.6rem;margin:.2rem 0}.muted{color:#9eafb9}.status{border:1px solid #39515e;border-radius:20px;padding:6px 11px;font-size:.82rem}main{display:grid;grid-template-columns:minmax(0,2fr) minmax(250px,1fr);gap:16px;margin-top:18px}.panel{background:#182630;border:1px solid #2d424e;border-radius:14px;padding:14px}svg{width:100%;height:auto;display:block;background:#14212a;border-radius:10px}.node{fill:#7ed6b2;stroke:#d7fff0;stroke-width:2}.node.local{fill:#f2c879}.node-label{fill:#e9f0f4;font-size:13px}.link{stroke:#78a9c5;stroke-width:2;fill:none}.link.declared{stroke-dasharray:7 6;opacity:.65}.link-label{fill:#a9bfcb;font-size:10px}li{margin:10px 0;padding-bottom:10px;border-bottom:1px solid #2d424e;overflow-wrap:anywhere}.small{font-size:.82rem;color:#9eafb9}button{background:#285c55;color:white;border:0;border-radius:8px;padding:9px 13px;font:inherit}@media(max-width:720px){main{grid-template-columns:1fr}}
</style></head><body>
<header><div><h1>LWeb Node Map</h1><div class="muted">Canonical RP13 engine · observed topology projection</div></div><div class="status" id="status">Connecting…</div></header>
<main><section class="panel"><h2>Topology</h2><svg id="plot" viewBox="0 0 900 520" role="img" aria-label="Topology nodes and reported links"></svg><p class="small">Lines represent link records in the topology data, not inferred reachability or authorized routes. Dashed lines are declared or discovered relationships. Unlocated nodes use a layout-only position; that position is not geographic evidence.</p></section><section class="panel"><h2>Node details</h2><button id="refresh">Refresh</button><ul id="nodes"><li class="muted">Waiting for node observations…</li></ul><div class="small" id="meta"></div></section></main>
<script>
const $=id=>document.getElementById(id);
function esc(v){return String(v??"").replace(/[&<>"']/g,c=>({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;',"'":"&#39;"}[c]));}
function render(data){
 const nodes=data.nodes||[],links=data.links||[],gps=nodes.filter(n=>Number.isFinite(n.lat)&&Number.isFinite(n.lon));
 $("status").textContent=nodes.length+" nodes · revision "+data.revision;
 const viewMode=gps.length?"GPS coordinate view":"Relative layout";
 $("meta").textContent=viewMode+" · "+links.length+" reported links · "+(data.observations||[]).length+" observations · MNP topology schema "+(data.mnp?.enabled?"available; routing disabled":"unavailable");
 $("nodes").innerHTML=nodes.length?nodes.map(n=>"<li><b>"+esc(n.label)+"</b><div class='small'>"+esc(n.id)+" · "+esc(n.evidence)+" · "+esc(n.availability||"local")+"</div><div class='small'>"+(n.lat==null?"No GPS keyframe":Number(n.lat).toFixed(5)+", "+Number(n.lon).toFixed(5))+" · authorization: "+esc(n.authorization||"not-authorized")+"</div></li>").join(""):"<li class='muted'>No admitted RP13 nodes yet. The native transport adapter must submit received 13-byte frames to the local frame-ingress endpoint.</li>";
 const svg=$("plot"),w=900,h=520,p=48;let out="<defs><marker id='arrow' markerWidth='8' markerHeight='8' refX='7' refY='3' orient='auto'><path d='M0,0 L0,6 L7,3 z' fill='#78a9c5'/></marker></defs><rect x='0' y='0' width='900' height='520' fill='#14212a'/>";
 for(let i=0;i<=8;i++){let x=p+i*(w-2*p)/8;out+="<line x1='"+x+"' y1='"+p+"' x2='"+x+"' y2='"+(h-p)+"' stroke='#2d424e'/>";let y=p+i*(h-2*p)/8;out+="<line x1='"+p+"' y1='"+y+"' x2='"+(w-p)+"' y2='"+y+"' stroke='#2d424e'/>";}
 const positions=new Map(),unlocated=nodes.filter(n=>!Number.isFinite(n.lat)||!Number.isFinite(n.lon));
 if(gps.length){
  let minLat=Math.min(...gps.map(n=>n.lat)),maxLat=Math.max(...gps.map(n=>n.lat)),minLon=Math.min(...gps.map(n=>n.lon)),maxLon=Math.max(...gps.map(n=>n.lon));
  if(minLat===maxLat){minLat-=.001;maxLat+=.001}if(minLon===maxLon){minLon-=.001;maxLon+=.001}
  const geoWidth=unlocated.length?570:(w-2*p);
  for(const n of gps)positions.set(n.id,{x:p+(n.lon-minLon)/(maxLon-minLon)*geoWidth,y:h-p-(n.lat-minLat)/(maxLat-minLat)*(h-2*p)});
  if(unlocated.length){
   const cols=Math.max(1,Math.ceil(Math.sqrt(unlocated.length))),rows=Math.max(1,Math.ceil(unlocated.length/cols));
   unlocated.forEach((n,i)=>{const x=690+(i%cols)*150/Math.max(1,cols-1),y=90+Math.floor(i/cols)*330/Math.max(1,rows-1);positions.set(n.id,{x,y});});
   out+="<text x='765' y='45' text-anchor='middle' fill='#9eafb9' font-size='11'>UNLOCATED</text>";
  }
 }else if(nodes.length){
  const cols=Math.max(1,Math.ceil(Math.sqrt(nodes.length))),rows=Math.max(1,Math.ceil(nodes.length/cols));
  for(let i=0;i<nodes.length;i++){const n=nodes[i],x=cols===1?w/2:p+(i%cols)*(w-2*p)/(cols-1),y=rows===1?h/2:p+Math.floor(i/cols)*(h-2*p)/(rows-1);positions.set(n.id,{x,y});}
 }
 for(const link of links){
  const a=positions.get(link.from),b=positions.get(link.to);if(!a||!b)continue;
  const evidence=String(link.evidence||"declared"),dashed=evidence!=="observed"||String(link.state||"").toLowerCase()==="discovered";
  const directed=link.directed===true;
  out+="<line class='link"+(dashed?" declared":"")+"' x1='"+a.x+"' y1='"+a.y+"' x2='"+b.x+"' y2='"+b.y+"'"+(directed?" marker-end='url(#arrow)'":"")+"/>";
 }
 for(const n of nodes){const pos=positions.get(n.id);if(!pos)continue;const local=n.source==="local-host";out+="<circle class='node"+(local?" local":"")+"' cx='"+pos.x+"' cy='"+pos.y+"' r='"+(local?12:9)+"'/><text class='node-label' x='"+(pos.x+13)+"' y='"+(pos.y-12)+"'>"+esc(n.label)+"</text>";}
 if(!nodes.length)out+="<text x='450' y='250' text-anchor='middle' fill='#9eafb9' font-size='18'>Waiting for RP13 nodes</text>";
 if(gps.length<nodes.length)out+="<text x='450' y='505' text-anchor='middle' fill='#9eafb9' font-size='11'>"+(nodes.length-gps.length)+" node(s) without GPS coordinates are shown in layout-only positions</text>";
 svg.innerHTML=out;
}
async function refresh(){try{const r=await fetch('/v1/map',{cache:'no-store'});if(!r.ok)throw Error('HTTP '+r.status);render(await r.json());}catch(e){$("status").textContent='Map unavailable: '+e.message;}}
$("refresh").addEventListener('click',refresh);refresh();setInterval(refresh,3000);
</script></body></html>'''
