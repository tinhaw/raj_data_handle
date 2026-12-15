package com.rajads.erp.redemption;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rajads.erp.audit.AuditService;
import com.rajads.erp.shared.ApiException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.*;

/** Each authenticated request advances one item. Selected IDs are validated against the task and frozen server-side before confirmation. */
@Service @RequiredArgsConstructor
public class RedemptionTaskDeletionService {
 private final RedemptionTaskDeletionRepository jobs;
 private final RedemptionCodeTaskRepository tasks;
 private final RedemptionCodeBatchRepository batches;
 private final RedemptionDeletionService deletions;
 private final EntityManager em;
 private final PlatformTransactionManager tm;
 private final ObjectMapper mapper;
 private final AuditService audit;
 private final RedemptionRemoteDirectory directory;
 public record Scope(Long issueId,Long ownerId,Long marketId,String configurationId,Boolean selected,Boolean sharedApproved){
  Scope(Long issueId,Long ownerId,Long marketId,String configurationId){this(issueId,ownerId,marketId,configurationId,null,null);}
  Scope(Long issueId,Long ownerId,Long marketId,String configurationId,Boolean selected){this(issueId,ownerId,marketId,configurationId,selected,null);}
 }
 public record Preview(@jakarta.validation.constraints.Size(max=5000) List<@jakarta.validation.constraints.NotNull Long> issueIds, Long resumeJobId){}
 public record SharedPreview(@jakarta.validation.constraints.NotNull Long rowVersion,
     @jakarta.validation.constraints.NotEmpty @jakarta.validation.constraints.Size(max=5000) List<@jakarta.validation.constraints.NotNull Long> issueIds){}
 public record Item(Long issueId,String configurationId,String status,String message,
                    RedemptionDeletionService.View plan,List<String> sharedTasks){}
 public record Step(@jakarta.validation.constraints.NotNull Long rowVersion,
                    @jakarta.validation.constraints.NotBlank String phase){}
 public record Counts(int total,int skipped,int checked,int ready,int shared,int present,int unexecuted,
                      int kept,int deleted,int blocked,int unknown,boolean permissionBlocked,Set<String> otherTasks){
  static Counts of(List<Item> entries,int skipped,String taskNumber){
   int waiting=0,ready=0,shared=0,present=0,kept=0,deleted=0,blocked=0,unknown=0;
   boolean permissionBlocked=false;
   Set<String> others=new TreeSet<>();
   for(var item:entries){
    others.addAll(item.sharedTasks());
    if(!"DELETED".equals(item.status()) && item.plan()!=null && item.plan().observation()!=null
        && "PRESENT".equals(item.plan().observation().state()))present++;
    switch(item.status()){
     case "WAITING" -> waiting++;
     case "CHECKED" -> ready++;
     case "SHARED_SKIPPED" -> shared++;
     case "KEPT" -> kept++;
     case "DELETED" -> deleted++;
     case "BLOCKED" -> {blocked++;permissionBlocked|=item.message()!=null && item.message().contains("兑换码永久删除");}
     case "UNKNOWN" -> unknown++;
    }
   }
   others.remove(taskNumber);
   return new Counts(entries.size(),skipped,entries.size()-waiting,ready,shared,present,waiting+ready+blocked+shared,
       kept,deleted,blocked,unknown,permissionBlocked,others);
  }
 }
 public record View(Long id,Long rowVersion,Long taskId,String taskNumber,String status,boolean busy,List<Item> items,
                    boolean selectedOnly,boolean sharedReview,Counts counts,boolean scopeChanged){
  private View withItems(List<Item> rows){
   return new View(id,rowVersion,taskId,taskNumber,status,busy,rows,selectedOnly,sharedReview,counts,scopeChanged);
  }
  // Legacy clients require all identities for confirmation. The paged client uses task-wide counts.
  View page(int page,boolean sharedOnly){
   if(page==0 && !sharedOnly)return this;
   if(page<1)throw ApiException.badRequest("INVALID_PAGE","页码从 1 开始");
   return withItems(items.stream().filter(i->!sharedOnly || "SHARED_SKIPPED".equals(i.status()))
       .skip((page-1L)*50).limit(50).toList());
  }
 }
 public record Confirm(Long rowVersion,boolean confirmed,String taskNumber,Boolean sharedConfirmed){}
 private record Work(Long version,int index,Item item,boolean checking,boolean sharedApproved,List<Scope> saved){}
 private TransactionTemplate tx(){return new TransactionTemplate(tm);}

 public View latest(Long taskId){return tx().execute(s->{task(taskId);return jobs.findFirstByTaskIdOrderByIdDesc(taskId).map(job->view(job,true)).orElse(null);});}
 /** Only an idle, obsolete preflight can be replaced. Never expand selected IDs or carry shared consent. */
 public View restartPreview(Long taskId,Long jobId,Long rowVersion){return tx().execute(s->{
  var previous=locked(taskId,jobId);
  if(previous.isBusy() || !Set.of("CHECKING","CHECKED").contains(previous.getStatus())
      || !Objects.equals(previous.getRowVersion(),rowVersion)
      || !jobs.findFirstByTaskIdOrderByIdDesc(taskId).orElseThrow().getId().equals(jobId) || unchanged(previous))throw changed();
  var saved=frozen(previous);
  List<Long> selected=saved.stream().anyMatch(i->i.selected()!=null)
      ?saved.stream().filter(i->Boolean.TRUE.equals(i.selected())).map(Scope::issueId).toList():null;
  previous.setStatus("STOPPED");
  jobs.saveAndFlush(previous);
  return preview(taskId,new Preview(selected,null));
 });}
 public View preview(Long taskId){return preview(taskId,null);}
 public View preview(Long taskId,Preview request){return preview(taskId,request,Set.of());}
 /** A separate user selection can opt in only to shared items excluded by the latest preview. */
 public View previewShared(Long taskId,Long jobId,SharedPreview request){return tx().execute(s->{
  var previous=locked(taskId,jobId);
  if(request==null || request.issueIds()==null || request.issueIds().isEmpty() || request.issueIds().contains(null))
   throw ApiException.badRequest("SHARED_DELETE_SELECTION_REQUIRED","请主动选择需要单独处理的共享配置，默认不删除");
  if(previous.isBusy() || !Set.of("CHECKED","PAUSED","FINISHED").contains(previous.getStatus())
      || !Objects.equals(previous.getRowVersion(),request.rowVersion()) || !unchanged(previous)
      || !jobs.findFirstByTaskIdOrderByIdDesc(taskId).orElseThrow().getId().equals(jobId))throw changed();
  var entries=effectiveItems(previous);
  if(entries.stream().anyMatch(i->"CHECKED".equals(i.status())))
   throw ApiException.conflict("NON_SHARED_DELETE_PENDING","请先处理本轮非共享项，再单独决定共享配置");
  var ids=new HashSet<>(request.issueIds());
  var excluded=new HashSet<Long>();
  for(var entry:entries)if("SHARED_SKIPPED".equals(entry.status()))excluded.add(entry.issueId());
  if(!excluded.containsAll(ids))throw ApiException.badRequest("SHARED_DELETE_SELECTION_INVALID","只能选择本轮默认跳过的共享配置；不能加入其他项或旧的未知请求");
  return preview(taskId,new Preview(request.issueIds(),null),ids);
 });}
 private View preview(Long taskId,Preview request,Set<Long> sharedApprovals){return tx().execute(s->{
  em.refresh(task(taskId),LockModeType.PESSIMISTIC_WRITE);
  var previous=jobs.findFirstByTaskIdOrderByIdDesc(taskId).orElse(null);
  List<Long> selected=request==null?null:request.issueIds();
  if(request!=null && request.resumeJobId()!=null){
   if(selected!=null || previous==null || !previous.getId().equals(request.resumeJobId()) || !unchanged(previous))throw changed();
   var saved=frozen(previous);
   selected=saved.stream().anyMatch(i->i.selected()!=null)?saved.stream().filter(i->Boolean.TRUE.equals(i.selected())).map(Scope::issueId).toList():null;
  }
  var scope=scope(taskId);
  if(selected!=null){
   var ids=new HashSet<>(selected);
   if(ids.isEmpty() || ids.contains(null) || !scope.stream().map(Scope::issueId).collect(java.util.stream.Collectors.toSet()).containsAll(ids))
    throw ApiException.badRequest("TASK_DELETE_SELECTION_INVALID","请选择当前任务中的配置；不能删除其他任务或空清单");
   scope=scope.stream().map(i->new Scope(i.issueId(),i.ownerId(),i.marketId(),i.configurationId(),ids.contains(i.issueId()))).toList();
  }
  if(!sharedApprovals.isEmpty())scope=scope.stream().map(i->new Scope(i.issueId(),i.ownerId(),i.marketId(),i.configurationId(),i.selected(),sharedApprovals.contains(i.issueId())?true:null)).toList();
  if(previous!=null && (previous.isBusy() || Set.of("CHECKING","RUNNING").contains(previous.getStatus()))){
   if(!sameScope(frozen(previous),scope))throw ApiException.conflict("TASK_DELETE_RUNNING","已有删除预检或执行正在处理中，请先查看原进度");
   if(previous.isBusy() || "CHECKING".equals(previous.getStatus()))return view(previous);
  }
  if(previous!=null && request!=null && request.resumeJobId()!=null && !unchanged(previous))throw changed();
  // A fresh scope is an explicit new preview. Its confirmation can never reuse an old job.
  if(previous!=null){previous.setStatus("STOPPED");jobs.saveAndFlush(previous);}
  var entries=new ArrayList<Item>();var identities=new HashSet<String>();
  int skipped=0;
  for(var target:scope){
   if(Boolean.FALSE.equals(target.selected()))continue;
   if(!RemoteConfigurationIds.isValid(target.configurationId())){
    skipped++;continue;
   }
   String identity=target.marketId()+":"+target.configurationId();
   if(identities.add(identity)) entries.add(new Item(target.issueId(),target.configurationId(),"WAITING","等待核验",null,List.of()));
  }
  var job=new RedemptionTaskDeletion();job.setTaskId(taskId);job.setStatus(entries.isEmpty()?"CHECKED":"CHECKING");job.setScopeJson(json(scope));job.setItemsJson(json(entries));jobs.saveAndFlush(job);
  audit.record("REDEMPTION_TASK_DELETE_PREVIEW","REDEMPTION_TASK_DELETION",job.getId().toString(),null,null,Map.of("taskId",taskId,"items",entries.size(),"skipped",skipped));
  return view(job,false,scope,entries);
 });}
 public View confirm(Long taskId,Long jobId,Confirm request){return tx().execute(s->{
  var job=locked(taskId,jobId);
  if(request==null || !request.confirmed() || !Objects.equals(task(taskId).taskNumber(),request.taskNumber()))
   throw ApiException.badRequest("TASK_DELETE_CONFIRMATION_REQUIRED","请输入任务编号，确认删除本次通过预检的剩余配置及共享影响");
  var saved=frozen(job);
  if(!"CHECKED".equals(job.getStatus()) || job.isBusy() || !Objects.equals(request.rowVersion(),job.getRowVersion())
      || job.getUpdatedAt().isBefore(Instant.now().minusSeconds(300)) || !unchanged(job,saved)) throw changed();
  var entries=defaultSharedItems(job,items(job),saved);
  if(entries.stream().noneMatch(i->"CHECKED".equals(i.status()))) throw changed();
  if(entries.stream().anyMatch(i->"CHECKED".equals(i.status()) && shared(i,taskId)) && !Boolean.TRUE.equals(request.sharedConfirmed()))
   throw ApiException.badRequest("SHARED_DELETE_CONFIRMATION_REQUIRED","共享配置需要单独确认影响范围，普通确认不会删除共享项");
  job.setItemsJson(json(entries));
  job.setStatus("RUNNING");jobs.saveAndFlush(job);
  audit.record("REDEMPTION_TASK_DELETE_CONFIRMED","REDEMPTION_TASK_DELETION",jobId.toString(),null,null,Map.of("taskId",taskId,"taskNumber",request.taskNumber(),
      "sharedConfirmed",Boolean.TRUE.equals(request.sharedConfirmed()),"skipped",skipped(saved),
      "approvedItems",entries.stream().filter(i->"CHECKED".equals(i.status())).map(i->Map.of("issueId",i.issueId(),"configurationId",i.configurationId(),"sharedTasks",i.sharedTasks())).toList(),
      "excludedItems",entries.stream().filter(i->!"CHECKED".equals(i.status())).map(i->Map.of("issueId",i.issueId(),"status",i.status())).toList()));
  return view(job,false,saved,entries);
 });}
 public View get(Long taskId,Long jobId){return tx().execute(s->view(require(taskId,jobId),true));}

 public View next(Long taskId,Long jobId){return next(taskId,jobId,null);}
 public View next(Long taskId,Long jobId,Step step){
  Work work=tx().execute(s->{var job=locked(taskId,jobId);
   if(step!=null && (!Objects.equals(step.rowVersion(),job.getRowVersion())
       || !job.getStatus().equals(step.phase())))throw changed();
   if(job.isBusy()) return null;
   boolean checking="CHECKING".equals(job.getStatus());
   if(!checking && !"RUNNING".equals(job.getStatus())) return null;
   var saved=frozen(job);
   if(!checking && !unchanged(job,saved)){job.setStatus("PAUSED");jobs.saveAndFlush(job);return null;}
   var entries=items(job);int index=-1;
   for(int n=0;n<entries.size();n++) if((checking?"WAITING":"CHECKED").equals(entries.get(n).status())) {index=n;break;}
   if(index<0){job.setStatus(checking?"CHECKED":completion(entries));jobs.saveAndFlush(job);return null;}
   job.setBusy(true);job.setUpdatedAt(Instant.now());jobs.saveAndFlush(job);
   var target=entries.get(index);
   boolean approved=saved.stream().anyMatch(row->row.issueId().equals(target.issueId()) && Boolean.TRUE.equals(row.sharedApproved()));
   return new Work(job.getRowVersion(),index,target,checking,approved,saved);
  });
  if(work==null){
   var current=get(taskId,jobId);
   return step==null?current:current.withItems(List.of());
  }
  Item result;boolean pause=false;
  try{
   var fresh=deletions.previewForTask(work.item().issueId());
   if(work.checking() && Set.of("UNKNOWN","DELETING").contains(fresh.status())) fresh=deletions.reconcile(work.item().issueId());
   if(!"CHECKED".equals(fresh.status())){
    result=item(work.item(),fresh,Set.of("DELETED","KEPT").contains(fresh.status())?fresh.status():"UNKNOWN",recoveryMessage(fresh));
    pause=!work.checking() && !Set.of("DELETED","KEPT").contains(fresh.status());
   }else if(shared(item(work.item(),fresh,"CHECKED",""),taskId) && !work.sharedApproved()){
    result=item(work.item(),fresh,"SHARED_SKIPPED","与其他任务共享，默认不删除；可在本轮结束后单独选择并确认");
   }else if(work.checking()){
    deletions.requirePermission(fresh);
    result=item(work.item(),fresh,"CHECKED","ABSENT".equals(fresh.remote().path("state").asText())?"已核验不存在；确认后登记主动删除，阻止重建":"可删除");
   }
   else{
    // Batch counters/versions change when a previous configuration is deleted. All target
    // parameters, issue versions, remote fingerprints and shared identities must still match.
    if(!sameApproval(work.item().plan(),fresh)) throw changed();
    var deleted=deletions.confirm(work.item().issueId(),new RedemptionDeletionService.Confirm(fresh.id(),fresh.rowVersion(),true,fresh.configurationId(),work.sharedApproved()));
    result=item(work.item(),deleted,"DELETED","ABSENT".equals(fresh.remote().path("state").asText())?"远端原本已不存在，已登记主动删除":"已删除并核验");
   }
  }catch(RuntimeException error){
   var current=deletions.current(work.item().issueId());
   boolean unknown=current!=null && Set.of("DELETING","UNKNOWN").contains(current.status());
   // A permission failure after a successful read must retain that read and its shared scope.
   var retained=current!=null?current:work.item().plan();
   String message=unknown?"删除结果待核对，禁止重发。"+(error instanceof ApiException api
       && "REMOTE_DELETE_RESULT_UNCONFIRMED".equals(api.getCode())?api.getMessage():""):failureMessage(error,retained);
   result=retained==null?new Item(work.item().issueId(),work.item().configurationId(),unknown?"UNKNOWN":"BLOCKED",
       message,null,work.item().sharedTasks()):item(work.item(),retained,unknown?"UNKNOWN":"BLOCKED",message);
   pause=!work.checking();
  }
  Item completed=result;boolean paused=pause;
  return tx().execute(s->{var job=locked(taskId,jobId);
   // A late response may arrive after reconciliation. Never overwrite its decision.
   if(!job.isBusy() || !Objects.equals(job.getRowVersion(),work.version()))throw changed();
   var entries=new ArrayList<>(items(job));
   entries.set(work.index(),completed);
   job.setItemsJson(json(entries));job.setBusy(false);
   if(paused)job.setStatus("PAUSED");
   else if(entries.stream().noneMatch(i->(work.checking()?"WAITING":"CHECKED").equals(i.status())))
    job.setStatus(work.checking()?"CHECKED":unchanged(job,work.saved())?completion(entries):"PAUSED");
   jobs.saveAndFlush(job);
   var current=view(job,work.checking() && "CHECKED".equals(job.getStatus()),work.saved(),entries);
   return step==null?current:current.withItems(List.of(current.items().get(work.index())));
  });
 }

 private String failureMessage(RuntimeException failure,RedemptionDeletionService.View plan){
  String identity="";
  if(plan!=null){
   String accountName="ID "+plan.parameters().accountId();
   try {var account=directory.find(plan.parameters().accountId()).orElse(null);if(account!=null)accountName=account.username();}
   catch(RuntimeException ignored){/* A failed directory read must not prevent saving the original failure. */}
   identity=plan.parameters().marketName()+" / 账号 "+accountName+"：";
  }
  if(failure instanceof ApiException api){
   if("DELETE_NOT_AUTHORIZED".equals(api.getCode()) || "DELETE_PERMISSION_REJECTED".equals(api.getCode())
       && api.getMessage().contains("ERP_REDEMPTION_DELETE"))
    return identity+"本系统尚未开启“兑换码永久删除”能力。请由账号管理员在“盘口与远端账号”中授权后重新预检；未提交删除。";
   if("DELETE_PERMISSION_REJECTED".equals(api.getCode()))
    return identity+"删除能力检查未通过："+api.getMessage()+"；未提交删除，请检查账号授权后重新预检。";
   if(api.getStatus().value()==401)return identity+"登录状态已失效，请重新登录后预检；未提交删除。";
   if(api.getStatus().value()==403)return identity+"当前账号没有所需操作权限，请联系管理员检查授权；未提交删除。";
   if("TASK_DELETE_STATE_CHANGED".equals(api.getCode()))return identity+"配置或共享范围已变化，请重新预检并确认；未提交删除。";
   return identity+api.getMessage()+"；本项未提交删除，请重新预检。";
  }
  return identity+"删除前检查暂不可用，请稍后重新预检；本项未提交删除。";
 }

 /** After a lost request, only reconcile an attempted item; never replay its DELETE. */
 public View reconcile(Long taskId,Long jobId){
  var job=tx().execute(s->{var j=locked(taskId,jobId);
   if(j.isBusy() && j.getUpdatedAt().isAfter(Instant.now().minusSeconds(180))) throw ApiException.conflict("TASK_DELETE_RUNNING","当前请求仍在执行，请稍后刷新进度");return view(j);});
  var refreshed=new ArrayList<Item>();
  for(var entry:job.items()){
   var current=entry.configurationId()==null?null:deletions.current(entry.issueId());
   if(current!=null && Set.of("DELETING","UNKNOWN").contains(current.status())){
    try{current=deletions.reconcile(entry.issueId());}catch(RuntimeException ignored){/* Read-only; retain the hold. */}
   }
   refreshed.add(current!=null && "KEPT".equals(current.status())?item(entry,current,"KEPT","已核验并明确保留，旧删除不会重放"):
       current!=null && "DELETED".equals(current.status())?item(entry,current,"DELETED","已核验删除"):
       current!=null && Set.of("DELETING","UNKNOWN").contains(current.status())?item(entry,current,"UNKNOWN",recoveryMessage(current)):
       current!=null && "CHECKED".equals(current.status())?item(entry,current,"CHECKED","尚未提交删除；核对剩余清单并重新确认后继续"):entry);
  }
  return tx().execute(s->{var current=locked(taskId,jobId);
   if(!Objects.equals(current.getRowVersion(),job.rowVersion())) throw changed();
   current.setBusy(false);current.setStatus("PAUSED");current.setItemsJson(json(defaultSharedItems(current,refreshed)));jobs.saveAndFlush(current);return view(current);});
 }
 private String recoveryMessage(RedemptionDeletionService.View plan){
  return plan.observation()!=null?plan.observation().message():plan.message();
 }
 private String completion(List<Item> entries){
  return entries.stream().anyMatch(i->Set.of("UNKNOWN","BLOCKED","WAITING").contains(i.status()))?"PAUSED":"FINISHED";
 }
 private Item item(Item original,RedemptionDeletionService.View plan,String status,String message){
  var shared=tx().execute(s->plan.parameters().sharedBatches().stream().map(b->batches.findById(b.id()).orElseThrow())
      .map(b->task(b.getTaskId()).taskNumber()).distinct().sorted().toList());
  return new Item(original.issueId(),original.configurationId(),status,message,plan,shared);
 }
 private boolean sameApproval(RedemptionDeletionService.View approved,RedemptionDeletionService.View fresh){
  return approved!=null && approved.configurationId().equals(fresh.configurationId())
      && approved.remote().equals(fresh.remote()) && normalized(approved).equals(normalized(fresh));
 }
 private ObjectNode normalized(RedemptionDeletionService.View plan){
  ObjectNode node=mapper.valueToTree(plan.parameters());node.remove("batchVersion");
  node.withArray("sharedBatches").forEach(b->((ObjectNode)b).remove("rowVersion"));return node;
 }
 private List<Scope> frozen(RedemptionTaskDeletion job){try{return mapper.readValue(job.getScopeJson(),mapper.getTypeFactory().constructCollectionType(List.class,Scope.class));}catch(java.io.IOException ex){throw changed();}}
 private boolean shared(Item item,Long taskId){return item.sharedTasks().stream().anyMatch(t->!task(taskId).taskNumber().equals(t));}
 private List<Item> defaultSharedItems(RedemptionTaskDeletion job,List<Item> entries){
  return defaultSharedItems(job,entries,frozen(job));
 }
 private List<Item> defaultSharedItems(RedemptionTaskDeletion job,List<Item> entries,List<Scope> saved){
  var approved=new HashSet<Long>();saved.stream().filter(s->Boolean.TRUE.equals(s.sharedApproved())).forEach(s->approved.add(s.issueId()));
  String taskNumber=task(job.getTaskId()).taskNumber();
  return entries.stream().map(item->"CHECKED".equals(item.status()) && !approved.contains(item.issueId()) && item.sharedTasks().stream().anyMatch(t->!taskNumber.equals(t))
      ?new Item(item.issueId(),item.configurationId(),"SHARED_SKIPPED","与其他任务共享，默认不删除；可在本轮结束后单独选择并确认",item.plan(),item.sharedTasks()):item).toList();
 }
 private List<Item> effectiveItems(RedemptionTaskDeletion job){return defaultSharedItems(job,items(job));}
 private boolean unchanged(RedemptionTaskDeletion job){return unchanged(job,frozen(job));}
 private boolean unchanged(RedemptionTaskDeletion job,List<Scope> saved){
  var current=scope(job.getTaskId());
  if(saved.size()!=current.size())return false;
  var byId=new HashMap<Long,Scope>();
  for(var row:current)byId.put(row.issueId(),row);
  for(var row:saved){
   if(!new Scope(row.issueId(),row.ownerId(),row.marketId(),row.configurationId()).equals(byId.remove(row.issueId())))return false;
  }
  return byId.isEmpty();
 }
 private boolean sameScope(List<Scope> saved,List<Scope> current){
  // Legacy tasks have no reliable order within one date/tier. Compare all fields including selection.
  return saved.size()==current.size() && new HashSet<>(saved).equals(new HashSet<>(current));
 }
 private List<Scope> scope(Long taskId){
  // Only four scalar identity fields are needed. Avoid materializing entire issues and their owners.
  var rows=em.createQuery("""
      select i.id, case when o.reusedFromIssue is not null then null else coalesce(o.id,i.id) end, coalesce(o.remoteMarketId,i.remoteMarketId),
             case when o.id is null then i.remoteConfigurationId else o.remoteConfigurationId end
      from RedemptionCodeIssue i left join i.reusedFromIssue o
      join RedemptionCodeBatch b on b.id=i.batchId
      where b.taskId=:taskId order by i.batchId,i.claimDate,i.campaignTierId,i.id
      """,Scope.class).setParameter("taskId",taskId).getResultList();
  if(rows.stream().anyMatch(row->row.ownerId()==null))throw changed();
  return rows;
 }
 private RedemptionCodeTask task(Long id){return tasks.findById(id).orElseThrow(()->ApiException.notFound("兑换码任务"));}
 private RedemptionTaskDeletion require(Long taskId,Long id){var job=jobs.findById(id).orElseThrow(RedemptionTaskDeletionService::changed);if(!job.getTaskId().equals(taskId))throw changed();return job;}
 private RedemptionTaskDeletion locked(Long taskId,Long id){em.refresh(task(taskId),LockModeType.PESSIMISTIC_WRITE);var j=require(taskId,id);em.refresh(j,LockModeType.PESSIMISTIC_WRITE);return j;}
 private List<Item> items(RedemptionTaskDeletion job){
  try{
   List<Item> rows=mapper.readValue(job.getItemsJson(),mapper.getTypeFactory().constructCollectionType(List.class,Item.class));
   // Earlier jobs stored a placeholder for every missing configuration. Keep their frozen scope intact.
   return rows.stream().filter(i->!"SKIPPED".equals(i.status())).toList();
  }catch(java.io.IOException ex){throw changed();}
 }
 private int skipped(List<Scope> saved){
  return (int)saved.stream().filter(i->!Boolean.FALSE.equals(i.selected()) && !RemoteConfigurationIds.isValid(i.configurationId())).count();
 }
 private View view(RedemptionTaskDeletion job){return view(job,false);}
 private View view(RedemptionTaskDeletion job,boolean verifyScope){
  return view(job,verifyScope,frozen(job),items(job));
 }
 private View view(RedemptionTaskDeletion job,boolean verifyScope,List<Scope> saved,List<Item> rows){
  String number=task(job.getTaskId()).taskNumber();
  var entries=defaultSharedItems(job,rows,saved);
  boolean stale=verifyScope && !job.isBusy() && Set.of("CHECKING","CHECKED").contains(job.getStatus()) && !unchanged(job,saved);
  return new View(job.getId(),job.getRowVersion(),job.getTaskId(),number,job.getStatus(),job.isBusy(),entries,
      saved.stream().anyMatch(i->i.selected()!=null),saved.stream().anyMatch(i->Boolean.TRUE.equals(i.sharedApproved())),
      Counts.of(entries,skipped(saved),number),stale);
 }
 private String json(Object value){try{return mapper.writeValueAsString(value);}catch(java.io.IOException ex){throw changed();}}
 private static ApiException changed(){return ApiException.conflict("TASK_DELETE_STATE_CHANGED","任务配置、共享范围或删除确认已变化，请重新预览确认");}
}
