(() => {
  const status=document.getElementById('database-status');
  const refresh=document.getElementById('refresh-database');
  const mask=document.getElementById('loading-mask');
  const content=document.getElementById('catalog-content');
  const menu=status.closest('details.catalog-menu');
  if(menu) {
    document.addEventListener('keydown',event=>{
      if(event.key==='Escape' && menu.open) {
        menu.open=false;
        menu.querySelector('summary').focus();
      }
    });
    document.addEventListener('click',event=>{
      if(menu.open && !menu.contains(event.target))menu.open=false;
    });
  }
  let stopView;
  function setLoading(loading) {
    content.inert=loading;
    content.setAttribute('aria-busy',String(loading));
    document.body.classList.toggle('is-loading',loading);
    mask.hidden=!loading;
    if(refresh)refresh.disabled=loading;
  }
  async function load(openCatalog) {
    setLoading(true);
    status.setAttribute('role','status');
    status.hidden=true;
    status.textContent='';
    try {
      const metadata=await openCatalog();
      if(stopView)stopView();
      MediaBuscaCatalog.reset();
      const view=document.body.dataset.version;
      if(view==='v1') {
        document.getElementById('classic-view').innerHTML=document.getElementById('classic-template').innerHTML;
        stopView=window.startCatalogV1(await MediaBuscaCatalog.legacyCategories());
      } else {
        const chunks=new Map([['bootstrap',await MediaBuscaCatalog.bootstrap()],['manifest',{movieChunkCount:32}]]);
        window.MediaBusca={chunks,load:(name)=>MediaBuscaCatalog.chunk(name)};
        stopView=window.startCatalogV2();
      }
      await stopView?.ready;
      const totals=await MediaBuscaDatabase.query(`SELECT (SELECT count(*) FROM movie) movies,
        (SELECT count(*) FROM links) links,(SELECT count(*) FROM jellyfin_movie) library`);
      const t=totals[0];
      status.textContent=metadata.name+' · '+t.movies.toLocaleString('es')+' películas · '+t.links.toLocaleString('es')+' enlaces · '+t.library+' ítems Jellyfin';
      status.hidden=status.dataset.summary==='hidden';
      setLoading(false);
      document.dispatchEvent(new CustomEvent('mediabusca-ready',{detail:totals[0]}));
    } catch(error) {
      console.error('[Catalogo Club-HD]',error);
      if(stopView){stopView();stopView=null;}
      const target=document.getElementById('app')||document.getElementById('classic-view');
      target?.replaceChildren();
      status.textContent='No se pudo cargar el catálogo. '+error.message;
      status.setAttribute('role','alert');
      status.hidden=false;
      if(menu)menu.open=true;
    } finally {setLoading(false);}
  }
  refresh?.addEventListener('click',()=>location.reload());
  window.MediaBuscaOpenDatabase=file=>load(()=>MediaBuscaDatabase.open(file));
  load(()=>MediaBuscaDatabase.openEmbedded());
})();
