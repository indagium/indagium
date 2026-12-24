// Website pictures as data. base: the window, at px per dp z, placed at left/top. lens: an enlarged cut-out of a recording, region in dp.
const L='#dde7d9',G='#1d4433';
const SHOTS={
 'crash':{bg:L,base:['S/looks',0,1280,56,56,1.25],lens:[['S/looks',0,1280,978,404,296,262,1.7,1060,120],['S/looks',0,1280,244,446,636,88,2.05,130,690]]},
 'filter':{bg:L,base:['L/cart',325,1280,56,56,1.25],lens:[['L/cart',325,1280,4,36,314,78,2.3,104,110],['L/cart',325,1280,318,260,576,162,2.1,330,560]]},
 'fold':{bg:L,base:['L/fold',374,1280,56,56,1.25],lens:[['L/fold',374,1280,262,250,640,82,2.0,240,400],['L/fold',539,1280,262,366,640,50,2.0,240,700]]},
 'notes':{bg:L,base:['F/copy',335,1280,56,56,1.25],lens:[['F/copy',335,1280,160,478,420,154,2.3,560,590]]},
 'diagram':{bg:L,base:['F/diagram',206,1280,56,56,1.25],lens:[['F/diagram',206,1280,650,132,625,220,1.9,340,530]]},
 'diagram-review':{bg:L,base:['F/diagram',5,1280,56,56,1.25],lens:[['F/diagram',5,1280,6,130,364,166,2.5,110,500]]},
 'ai':{bg:G,base:['F/ai',570,1280,56,56,1.25],lens:[['F/ai',570,1280,846,132,428,274,2.4,500,220]]},
 'sync':{bg:G,base:['F/open',330,960,56,56,1.62],lens:[['F/open',330,960,12,343,516,24,2.1,70,602]]},
 anr:{bg:L,base:['S/anr',0,1280,56,56,1.25],lens:[['S/anr',0,1280,316,322,562,262,1.95,420,420]]},
 dlt:{bg:L,base:['S/dlt',0,1280,56,56,1.25],lens:[['S/dlt',0,1280,246,306,634,176,2.05,240,560]]},
 'dlt-tags':{bg:L,base:['S/dlt',1,1280,56,56,1.25],lens:[['S/dlt',1,1280,6,38,232,142,2.9,104,110]]},
 'dlt-split':{bg:L,base:['S/dlt',2,1280,56,56,1.25],lens:[['S/dlt',2,1280,244,44,390,28,2.3,280,86],['S/dlt',2,1280,244,424,390,28,2.3,280,556]]},
 'json':{bg:L,base:['S/json',1,1280,56,56,1.25],lens:[['S/json',1,1280,270,98,540,292,2.0,470,340]]},
 'bugreport':{bg:L,base:['S/zip',150,1280,56,56,1.25],lens:[['S/zip',150,1280,428,240,424,322,2.2,340,210]]}};
if(typeof module!=='undefined')module.exports={SHOTS};
