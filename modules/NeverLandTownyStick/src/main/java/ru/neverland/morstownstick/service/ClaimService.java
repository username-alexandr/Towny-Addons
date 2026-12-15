package ru.neverland.morstownstick.service;

import com.palmergames.bukkit.towny.*;
import com.palmergames.bukkit.towny.object.Town;
import com.palmergames.bukkit.towny.object.WorldCoord;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import ru.neverland.core.*;
import ru.neverland.morstownstick.integration.*;
import ru.neverland.morstownstick.integration.ClaimBiomePreflight.Verdict;
import ru.neverland.morstownstick.model.CellKey;
import ru.neverland.morstownstick.plan.*;
import java.util.*;
import java.util.concurrent.*;

/** Saved city expansion proposals. Towny remains the sole claimant and bank caller. */
public final class ClaimService {
    private final JavaPlugin plugin;private final TownyFacade towny;private final TownyClaimAdapter adapter;
    private final SelectionService selections;private final BorderCache borders;private final ExpansionRepository repository;
    private final Map<UUID,UUID> active=new HashMap<>();private boolean closing;
    public ClaimService(JavaPlugin plugin,TownyFacade towny,TownyClaimAdapter adapter,SelectionService selections,MessageService messages,BorderCache borders){
        this.plugin=plugin;this.towny=towny;this.adapter=adapter;this.selections=selections;this.borders=borders;
        repository=new ExpansionRepository(plugin.getDataFolder().toPath().resolve("expansion-plans.yml"),r->AuditTrail.record(plugin,r));
        repository.load().whenComplete((value,error)->{if(error!=null)plugin.getLogger().log(java.util.logging.Level.SEVERE,"Планы расширения приостановлены; исходные данные сохранены",error);});
    }
    public ExpansionRepository repository(){return repository;}
    public boolean isBusy(UUID player){try(var guard=SuiteState.guard()){return active.containsValue(player);}}
    public void playerQuit(UUID player){/* Do not erase a durable intent or replay it when the player returns. */}
    public CompletionStage<Void> prepareClose(){try(var guard=SuiteState.guard()){closing=true;active.clear();return repository.prepareClose();}}
    public void shutdown(){prepareClose();}
    public void awaitClosed(){repository.awaitClosed();}
    private void writable(){if(closing||!repository.ready()||repository.busy())throw new IllegalStateException("Планы загружаются, сохраняются или требуют проверки администратора");if(!active.isEmpty())throw new IllegalStateException("Дождитесь завершения текущего присоединения земли");if(!plugin.getConfig().getBoolean("claim.enabled",true))throw new IllegalStateException("Планы расширения временно отключены. Сохранённые планы не потеряны");}
    public boolean canClaim(Player player,Town town){
        if(town==null||town.getMayor()==null)return false;
        if(town.getMayor().getUUID().equals(player.getUniqueId()))return true;
        return towny.isMayorOrAssistant(player)&&CouncilAccess.check(player,town.getUUID(),"claim_land",false);
    }
    private Town permitted(Player player,boolean mayor,int count){
        if(!player.hasPermission("morstownstick.claim"))throw new IllegalStateException("У вас нет права создавать и согласовывать планы расширения");
        Town town=towny.town(player);if(town==null)throw new IllegalStateException("Сначала вступите в город");
        if(mayor?!canClaim(player,town):!towny.isMayorOrAssistant(player))throw new IllegalStateException(mayor?"Расширять город может мэр или заместитель с выданным мэром правом в Совете":"Это действие доступно мэру и его заместителям");
        if(plugin.getConfig().getBoolean("claim.respect-towny-claim-permissions",true)&&(!player.hasPermission("towny.command.town.claim.town")||(count>1&&!player.hasPermission("towny.command.town.claim.town.multiple"))))throw new IllegalStateException("Towny не разрешает вам присоединять такое количество участков");
        return town;
    }
    private static final class OutsideTownException extends IllegalStateException {
        OutsideTownException() {
            super("Вы вне территории своего города");
        }
    }
    private void requireMapTerritory(Player player, Town town) {
        if (!towny.isOwnedBy(towny.cell(player.getLocation().getBlock()), town))
            throw new OutsideTownException();
    }
    public Town requireMapAccess(Player player) {
        if (SuiteState.frozen("NeverLandTownyStick"))
            throw new IllegalStateException("Захват участков временно отключён");
        Town town = towny.town(player);
        if (town == null) throw new IllegalStateException("Сначала вступите в город");
        requireMapTerritory(player, town);
        return permitted(player, true, 1);
    }
    private record Quote(List<CellKey> cells,double amount,boolean economy,int townSize,UUID mayor){}
    private Quote quote(Player player,Town town,Collection<CellKey> chosen,Verdict allowedBiomes)throws Exception{
        int maximum=Math.max(1,Math.min(64,plugin.getConfig().getInt("plans.max-chunks",64)));
        if(chosen.isEmpty()||chosen.size()>maximum)throw new IllegalStateException("Выберите от 1 до "+maximum+" участков для одного плана");
        for(var cell:chosen){if(!towny.isClaimableWorld(cell))throw new IllegalStateException("В мире "+cell.world()+" присоединение запрещено");if(!towny.isWilderness(cell))throw new IllegalStateException("Участок ["+cell.x()+", "+cell.z()+"] уже занят. Измените план");}
        var order=BfsPlanner.plan(chosen,towny.ownedCells(town));if(!order.unreachable().isEmpty())throw new IllegalStateException("Все участки должны соединяться с границей города");
        if(!town.hasUnlimitedClaims()&&town.availableTownBlocks()<chosen.size())throw new IllegalStateException("Городу не хватает доступных участков для всего плана");
        boolean economy=TownySettings.isUsingEconomy();if(economy&&(!TownyEconomyHandler.isActive()||TownyEconomyHandler.activeAdapter()==null))throw new IllegalStateException("Экономика Towny недоступна. Присоединение не запущено");
        var accepted=adapter.validateOnly(player,town,order.ordered().stream().map(CellKey::worldCoord).toList(),allowedBiomes);
        if(accepted.size()!=chosen.size()||!new HashSet<>(accepted.stream().map(CellKey::from).toList()).equals(new HashSet<>(chosen)))throw new IllegalStateException("Towny отклонил часть участков. Измените план");
        double amount=economy?(chosen.size()==1?town.getTownBlockCost():town.getTownBlockCostN(chosen.size())):0;
        if(!Double.isFinite(amount)||amount<0)throw new IllegalStateException("Towny вернул некорректную стоимость земли");
        return new Quote(order.ordered(),amount,economy,town.getNumTownBlocks(),town.getMayor().getUUID());
    }
    private Town recheck(Player player,ExpansionPlan plan,Verdict allowedBiomes,boolean fromMap)throws Exception{
        Town town=permitted(player,true,plan.cells().size());if(!town.getUUID().equals(plan.town()))throw new IllegalStateException("План принадлежит другому городу");
        if(fromMap)requireMapTerritory(player,town);
        var now=quote(player,town,plan.cells(),allowedBiomes);if(!now.mayor().equals(plan.mayor())||Double.compare(now.amount(),plan.estimate())!=0||now.economy()!=plan.economy()||now.townSize()!=plan.townSize()||!now.cells().equals(plan.cells()))throw new IllegalStateException("Мэр, границы или цена изменились. Обновите план и согласуйте новую версию");
        if(!adapter.canAfford(town,plan.cells().size()))throw new IllegalStateException("В казне недостаточно денег для всего плана");
        return town;
    }
    private ExpansionPlan find(UUID id){var plan=repository.state().plans().get(id);if(plan==null)throw new IllegalStateException("План не найден");return plan;}
    private ExpansionPlan own(Player player,UUID id){var plan=find(id);Town town=towny.town(player);if(town==null||!town.getUUID().equals(plan.town()))throw new IllegalStateException("План принадлежит другому городу");return plan;}
    @FunctionalInterface private interface BiomeAction<T> { CompletionStage<T> run(Verdict allowed)throws Exception; }
    private <T> CompletionStage<T> withBiomes(Player player,Collection<CellKey> cells,BiomeAction<T> action){
        CompletableFuture<T> result=new CompletableFuture<>();
        try{
            adapter.checkBiomes(cells.stream().map(CellKey::worldCoord).toList()).whenComplete((allowed,error)->{
                if(error!=null){result.completeExceptionally(error);return;}
                try{
                    SuiteScheduler.entityLater(plugin,player,()->{
                        try(var guard=SuiteState.guard()){
                            if(!player.isOnline())throw new IllegalStateException("Игрок вышел до проверки участков");
                            action.run(allowed).whenComplete((value,failure)->{
                                if(failure!=null)result.completeExceptionally(failure);else result.complete(value);
                            });
                        }catch(Throwable failure){result.completeExceptionally(failure);}
                    },()->result.completeExceptionally(new IllegalStateException("Игрок вышел до проверки участков")),1);
                }catch(Throwable failure){result.completeExceptionally(failure);}
            });
        }catch(Throwable failure){result.completeExceptionally(failure);}
        return result;
    }
    public ExpansionPlan view(Player player,UUID id){try(var guard=SuiteState.guard()){return own(player,id);}}
    public Optional<ExpansionPlan> openPlan(Player player){try(var guard=SuiteState.guard()){
        Town town=towny.town(player);
        return town==null?Optional.empty():repository.state().plans().values().stream()
            .filter(plan->plan.town().equals(town.getUUID())&&plan.open()).findFirst();
    }}
    public CompletionStage<ExpansionPlan> create(Player player)throws Exception{try(var guard=SuiteState.guard()){
        return createSelected(player,selections.snapshot(player.getUniqueId()),false);
    }}
    /** The map uses its own selection; never mixes it with selections left by the stick. */
    public CompletionStage<ExpansionPlan> createFromMap(Player player,Collection<CellKey> cells)throws Exception{try(var guard=SuiteState.guard()){
        Town town=permitted(player,true,cells.size());
        requireMapTerritory(player,town);
        return createSelected(player,List.copyOf(cells),true);
    }}
    private CompletionStage<ExpansionPlan> createSelected(Player player,Collection<CellKey> selected,boolean mayor)throws Exception{
        writable();Town town=permitted(player,mayor,selected.size());
        for(var p:repository.state().plans().values())if(p.town().equals(town.getUUID())&&p.open())throw new IllegalStateException("У города уже есть открытый план: "+p.id()+". Используйте /t stick show "+p.id());
        List<CellKey> cells=List.copyOf(selected);
        return withBiomes(player,cells,allowed->{
            writable();Town current=permitted(player,mayor,cells.size());
            if(!current.getUUID().equals(town.getUUID()))throw new IllegalStateException("Город изменился во время проверки");
            if(mayor)requireMapTerritory(player,current);
            for(var p:repository.state().plans().values())if(p.town().equals(current.getUUID())&&p.open())throw new IllegalStateException("У города уже есть открытый план: "+p.id());
            var q=quote(player,current,cells,allowed);long now=System.currentTimeMillis();
            var plan=new ExpansionPlan(UUID.randomUUID(),current.getUUID(),player.getUniqueId(),q.mayor(),1,now,now,q.cells(),q.amount(),q.economy(),q.townSize(),ExpansionPlan.Status.DRAFT,null,List.of(),"Смета готова. Деньги не списаны; требуется согласование мэра или уполномоченного заместителя");
            return save(player,plan);
        });
    }
    public CompletionStage<ExpansionPlan> revise(Player player,UUID id,int revision)throws Exception{try(var guard=SuiteState.guard()){
        writable();var old=own(player,id);old.requireRevision(revision);Town town=permitted(player,false,old.cells().size());if(old.status()!=ExpansionPlan.Status.DRAFT&&old.status()!=ExpansionPlan.Status.APPROVED)throw new IllegalStateException("Этот план нельзя изменять");if(!old.author().equals(player.getUniqueId())&&!town.getMayor().getUUID().equals(player.getUniqueId()))throw new IllegalStateException("Изменить план может его автор или мэр");
        var selected=selections.snapshot(player.getUniqueId());List<CellKey> cells=List.copyOf(selected.isEmpty()?old.cells():selected);
        return withBiomes(player,cells,allowed->{
            writable();var fresh=own(player,id);fresh.requireRevision(revision);Town current=permitted(player,false,cells.size());
            if(fresh.status()!=ExpansionPlan.Status.DRAFT&&fresh.status()!=ExpansionPlan.Status.APPROVED)throw new IllegalStateException("Этот план нельзя изменять");
            if(!fresh.author().equals(player.getUniqueId())&&!current.getMayor().getUUID().equals(player.getUniqueId()))throw new IllegalStateException("Изменить план может его автор или мэр");
            var q=quote(player,current,cells,allowed);
            var next=new ExpansionPlan(fresh.id(),fresh.town(),fresh.author(),q.mayor(),Math.addExact(fresh.revision(),1),fresh.created(),System.currentTimeMillis(),q.cells(),q.amount(),q.economy(),q.townSize(),ExpansionPlan.Status.DRAFT,null,List.of(),"Новая смета; прежнее согласование снято");
            return save(player,next);
        });
    }}
    public CompletionStage<ExpansionPlan> approve(Player player,UUID id,int revision)throws Exception{
        return approve(player,id,revision,false);
    }
    public CompletionStage<ExpansionPlan> approveFromMap(Player player,UUID id,int revision)throws Exception{
        return approve(player,id,revision,true);
    }
    private CompletionStage<ExpansionPlan> approve(Player player,UUID id,int revision,boolean fromMap)throws Exception{try(var guard=SuiteState.guard()){
        writable();var p=own(player,id);p.requireRevision(revision);
        return withBiomes(player,p.cells(),allowed->{
            writable();var fresh=own(player,id);fresh.requireRevision(revision);recheck(player,fresh,allowed,fromMap);
            return save(player,fresh.approve(player.getUniqueId(),revision,System.currentTimeMillis(),true));
        });
    }}
    public CompletionStage<ExpansionPlan> cancel(Player player,UUID id,int revision){try(var guard=SuiteState.guard()){
        writable();var p=own(player,id);p.requireRevision(revision);Town town=permitted(player,false,p.cells().size());if(!p.author().equals(player.getUniqueId())&&!town.getMayor().getUUID().equals(player.getUniqueId()))throw new IllegalStateException("Отменить план может его автор или мэр");return save(player,p.cancel(System.currentTimeMillis()));
    }}
    public CompletionStage<ExpansionPlan> execute(Player player,UUID id,int revision)throws Exception{
        return execute(player,id,revision,false);
    }
    public CompletionStage<ExpansionPlan> executeFromMap(Player player,UUID id,int revision)throws Exception{
        return execute(player,id,revision,true);
    }
    private CompletionStage<ExpansionPlan> execute(Player player,UUID id,int revision,boolean fromMap)throws Exception{try(var guard=SuiteState.guard()){
        writable();var p=own(player,id);p.requireRevision(revision);
        return withBiomes(player,p.cells(),allowed->{
            writable();var fresh=own(player,id);fresh.requireRevision(revision);recheck(player,fresh,allowed,fromMap);
            var intent=fresh.intent(player.getUniqueId(),revision,System.currentTimeMillis(),true);active.put(id,player.getUniqueId());
            var committed=save(player,intent);committed.whenComplete((value,error)->{try(var locked=SuiteState.guard()){
                if(error!=null){active.remove(id);return;}if(closing)return;
                SuiteScheduler.entityLater(plugin,player,()->launch(player,intent,fromMap),()->observe(intent,null,"Уполномоченный игрок вышел до запуска. Требуется сверка; повтор запрещён"),1);
            }});return committed;
        });
    }}
    private void launch(Player player,ExpansionPlan intent,boolean fromMap){
        if(closing||!active.containsKey(intent.id()))return;
        withBiomes(player,intent.cells(),allowed->{
            if(!player.isOnline())throw new IllegalStateException("Уполномоченный игрок вышел до запуска");
            if(!plugin.getConfig().getBoolean("claim.enabled",true))throw new IllegalStateException("Модуль присоединения отключён до запуска");
            Town town;
            List<WorldCoord> accepted;
            try {
                town=recheck(player,intent,allowed,fromMap);
                accepted=adapter.validateAndCharge(player,town,intent.cells().stream().map(CellKey::worldCoord).toList(),allowed,()->{
                    try { recheck(player,intent,allowed,fromMap); }
                    catch (OutsideTownException | com.palmergames.bukkit.towny.exceptions.TownyException error) { throw error; }
                    catch (Exception error) { throw new IllegalStateException(error.getMessage(),error); }
                });
            } catch (OutsideTownException denial) {
                var approved=intent.stopBeforePayment(denial.getMessage(),System.currentTimeMillis());
                return save(player,approved).thenAccept(saved->{
                    try(var guard=SuiteState.guard()){active.remove(intent.id());}
                    reply(player,()->tell(player,denial.getMessage()+". Вернитесь в город и подтвердите захват ещё раз."));
                });
            }
            if(accepted.size()!=intent.cells().size()||!new HashSet<>(accepted.stream().map(CellKey::from).toList()).equals(new HashSet<>(intent.cells())))throw new IllegalStateException("Состав участков изменился при проверке Towny");
            adapter.claimObserved(player,town,accepted,(ignored,error)->observe(intent,player,error==null?"Towny закончил обработку. Владение проверено; списание средств этим подтверждением не доказано":"Towny завершился с ошибкой. Проверьте участки и банковский журнал"));
            return CompletableFuture.completedFuture(null);
        }).whenComplete((ignored,error)->{
            if(error!=null&&!closing)SuiteScheduler.get().runTask(plugin,()->observe(intent,player,"Присоединение не подтверждено: "+String.valueOf(root(error).getMessage())));
        });
    }
    private List<CellKey> owned(ExpansionPlan p){Town town=TownyAPI.getInstance().getTown(p.town());return town==null?List.of():p.cells().stream().filter(cell->towny.isOwnedBy(cell,town)).toList();}
    private void observe(ExpansionPlan intent,Player player,String reason){try(var guard=SuiteState.guard()){
        if(closing||!active.containsKey(intent.id()))return;
        var found=owned(intent);var next=intent.result(found,clip(reason),System.currentTimeMillis());
        save(player,next).whenComplete((saved,error)->{try(var locked=SuiteState.guard()){active.remove(intent.id());if(error!=null){plugin.getLogger().log(java.util.logging.Level.SEVERE,"Результат расширения требует ручной сверки "+intent.id(),error);return;}selections.removeAll(intent.author(),found);borders.invalidate(intent.town());if(player!=null)reply(player,()->show(player,saved.id()));}});
    }}
    public CompletionStage<ExpansionPlan> reconcile(CommandSender admin,UUID id,String reason){try(var guard=SuiteState.guard()){
        if(!admin.hasPermission("morstownstick.admin"))throw new IllegalStateException("Нет прав администратора");writable();var p=find(id);if(reason.isBlank()||reason.length()>600)throw new IllegalStateException("Укажите результат сверки (1–600 символов)");return save(admin,p.reconcile(owned(p),"Администратор "+admin.getName()+": "+reason,System.currentTimeMillis()));
    }}
    private CompletionStage<ExpansionPlan> save(CommandSender actor,ExpansionPlan plan){
        var previous=repository.state();var party=actor instanceof Player p?AuditTrail.player(p.getUniqueId()):new AuditRecord.Party("ADMIN","",actor==null?"Система":actor.getName(),"");
        var city=AuditTrail.town(plan.town());var record=new AuditRecord(AuditRecord.id(plugin.getName(),plan.id().toString(),plan.revision()+":"+plan.status()+":"+plan.updated()),plan.updated(),plugin.getName(),"CITY_EXPANSION",plan.status().name(),plan.id().toString(),party,city,city,"",0,"","Версия "+plan.revision()+"; участков "+plan.cells().size()+"; смета "+AuditTrail.money(plan.estimate())+"; наблюдается владение "+plan.observedOwned().size()+". "+plan.note());
        return repository.commit(previous,previous.with(plan),record).thenApply(v->plan);
    }
    public void start(Player player){SuiteScheduler.entity(plugin,player,()->{try{var town=towny.town(player);if(town!=null)for(var p:repository.state().plans().values())if(p.town().equals(town.getUUID())&&p.open()){show(player,p.id());return;}respond(player,create(player));}catch(Exception e){tell(player,e.getMessage());}});}
    public void command(Player player,String[] args){try{
        if(args.length==0||args[0].equalsIgnoreCase("plan")||args[0].equalsIgnoreCase("claim")){start(player);return;}
        String action=args[0].toLowerCase(Locale.ROOT);if(action.equals("plans")){list(player);return;}
        if(args.length<2)throw new IllegalStateException("Укажите полный ID плана из /t stick plans");UUID id=UUID.fromString(args[1]);
        if(action.equals("show")){show(player,id);return;}if(args.length!=3)throw new IllegalStateException("Укажите ID и номер версии из /t stick show "+id);int revision=Integer.parseInt(args[2]);
        respond(player,switch(action){case "approve"->approve(player,id,revision);case "execute"->execute(player,id,revision);case "revise"->revise(player,id,revision);case "cancel"->cancel(player,id,revision);default->throw new IllegalStateException("Неизвестное действие плана");});
    }catch(Exception error){tell(player,error.getMessage());}}
    public void respond(CommandSender sender,CompletionStage<ExpansionPlan> future){future.whenComplete((plan,error)->reply(sender,()->{if(error!=null)tell(sender,"Изменение не подтверждено: "+root(error).getMessage());else if(sender instanceof Player p)show(p,plan.id());else tell(sender,"Результат сверки сохранён: "+plan.id());}));}
    public void list(Player player){try(var guard=SuiteState.guard()){Town town=towny.town(player);if(town==null){tell(player,"Сначала вступите в город");return;}var plans=repository.state().plans().values().stream().filter(p->p.town().equals(town.getUUID())).sorted(Comparator.comparingLong(ExpansionPlan::updated).reversed()).limit(10).toList();tell(player,"Планы города (последние 10):");for(var p:plans)tell(player,p.id()+" • версия "+p.revision()+" • "+label(p));if(plans.isEmpty())tell(player,"Выберите участки палкой, затем /t stick plan");}}
    public void show(Player player,UUID id){try(var guard=SuiteState.guard()){
        var p=own(player,id);tell(player,"План "+p.id()+" • версия "+p.revision()+" • "+label(p));tell(player,"Участков: "+p.cells().size()+". Оценка цены: "+AuditTrail.money(p.estimate())+(p.economy()?" монет из казны":" (экономика Towny выключена)"));
        tell(player,"Оплату выполняет Towny; смета не подтверждает списание. "+p.note());
        for(var c:p.cells())tell(player,c.world()+" ["+c.x()+", "+c.z()+"]");
        if(p.status()==ExpansionPlan.Status.DRAFT)tell(player,"Мэр или заместитель с правом: /t stick approve "+id+" "+p.revision());
        if(p.status()==ExpansionPlan.Status.APPROVED)tell(player,"Мэр или заместитель с правом: /t stick execute "+id+" "+p.revision());
        if(p.status()==ExpansionPlan.Status.DRAFT||p.status()==ExpansionPlan.Status.APPROVED){tell(player,"Обновить смету: /t stick revise "+id+" "+p.revision());tell(player,"Отменить без запуска: /t stick cancel "+id+" "+p.revision());}
    }}
    private String label(ExpansionPlan p){return switch(p.status()){case DRAFT->"Ожидает согласования мэра или уполномоченного заместителя";case APPROVED->"Согласовано; ещё не запущено";case INTENT->active.containsKey(p.id())?"Присоединение выполняется":"Нужна сверка администратора; повтор запрещён";case REVIEW->"Нужна сверка администратора";case OBSERVED->"Все участки присоединены; платеж проверяется отдельно";case CANCELLED->"Отменено до запуска";case RECONCILED->"Администратор завершил сверку";};}
    private void reply(CommandSender sender,Runnable action){if(closing||sender==null||!plugin.isEnabled())return;SuiteScheduler.reply(plugin,sender,action);}
    private void tell(CommandSender sender,String value){sender.sendMessage("§a[Территории] §f"+value);}
    private static Throwable root(Throwable e){while(e.getCause()!=null)e=e.getCause();return e;}
    private static String clip(String value){return value.length()>1000?value.substring(0,1000):value;}
}
