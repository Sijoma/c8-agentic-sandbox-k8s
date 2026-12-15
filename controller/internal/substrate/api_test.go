package substrate_test

import (
	"context"
	"net"
	"testing"
	"time"

	ateapi "go.ate.dev/substrate/api/ateapi/v1"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/status"
	"google.golang.org/grpc/test/bufconn"
	"google.golang.org/protobuf/types/known/timestamppb"

	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/reconcile"
	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/substrate"
)

type fakeControl struct {
	ateapi.UnimplementedControlServer
	actors        map[string]*ateapi.Actor
	order         []string
	pageSizes     []int32
	updates       []*ateapi.Actor
	failUpdates   []codes.Code
	suspends      []*ateapi.SuspendActorRequest
	deletes       []*ateapi.DeleteActorRequest
	listAtespaces []string
}

func (f *fakeControl) ListActors(_ context.Context, req *ateapi.ListActorsRequest) (*ateapi.ListActorsResponse, error) {
	f.listAtespaces = append(f.listAtespaces, req.GetAtespace())
	f.pageSizes = append(f.pageSizes, req.GetOptions().GetPageSize())
	// Two actors per page, regardless of the page size, to exercise the paging.
	start := 0
	if token := req.GetOptions().GetPageToken(); token != "" {
		for i, name := range f.order {
			if name == token {
				start = i
			}
		}
	}
	end := min(start+2, len(f.order))
	response := &ateapi.ListActorsResponse{}
	for _, name := range f.order[start:end] {
		response.Actors = append(response.Actors, f.actors[name])
	}
	if end < len(f.order) {
		response.NextPageToken = f.order[end]
	}
	return response, nil
}

func (f *fakeControl) GetActor(_ context.Context, req *ateapi.GetActorRequest) (*ateapi.Actor, error) {
	actor, ok := f.actors[req.GetActor().GetName()]
	if !ok {
		return nil, status.Error(codes.NotFound, "no actor")
	}
	return actor, nil
}

func (f *fakeControl) UpdateActor(_ context.Context, req *ateapi.UpdateActorRequest) (*ateapi.Actor, error) {
	f.updates = append(f.updates, req.GetActor())
	if len(f.failUpdates) > 0 {
		code := f.failUpdates[0]
		f.failUpdates = f.failUpdates[1:]
		return nil, status.Error(code, "conflict")
	}
	return req.GetActor(), nil
}

func (f *fakeControl) SuspendActor(_ context.Context, req *ateapi.SuspendActorRequest) (*ateapi.SuspendActorResponse, error) {
	f.suspends = append(f.suspends, req)
	if _, ok := f.actors[req.GetActor().GetName()]; !ok {
		return nil, status.Error(codes.NotFound, "no actor")
	}
	return &ateapi.SuspendActorResponse{}, nil
}

func (f *fakeControl) DeleteActor(_ context.Context, req *ateapi.DeleteActorRequest) (*ateapi.Actor, error) {
	f.deletes = append(f.deletes, req)
	if _, ok := f.actors[req.GetActor().GetName()]; !ok {
		return nil, status.Error(codes.NotFound, "no actor")
	}
	return f.actors[req.GetActor().GetName()], nil
}

var created = time.Date(2026, 12, 13, 10, 0, 0, 0, time.UTC)

func (f *fakeControl) add(name string, state ateapi.ActorState, labels map[string]string, updated *time.Time) {
	meta := &ateapi.ResourceMetadata{
		Atespace: "c8-poc", Name: name, Uid: "uid-" + name, Version: 4, CreateTime: timestamppb.New(created),
	}
	if updated != nil {
		meta.UpdateTime = timestamppb.New(*updated)
	}
	f.actors[name] = &ateapi.Actor{
		Metadata:       meta,
		ActorTemplate:  &ateapi.ObjectRef{Atespace: "c8-poc", Name: "py312-v1"},
		WorkerSelector: &ateapi.Selector{MatchLabels: labels},
		Status:         &ateapi.ActorStatus{State: state},
	}
	f.order = append(f.order, name)
}

func start(t *testing.T) (*fakeControl, *substrate.API) {
	t.Helper()
	listener := bufconn.Listen(1 << 20)
	server := grpc.NewServer()
	control := &fakeControl{actors: map[string]*ateapi.Actor{}}
	ateapi.RegisterControlServer(server, control)
	go func() { _ = server.Serve(listener) }()
	t.Cleanup(server.Stop)
	conn, err := grpc.NewClient("passthrough:///bufnet",
		grpc.WithContextDialer(func(ctx context.Context, _ string) (net.Conn, error) { return listener.DialContext(ctx) }),
		grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	return control, substrate.New(ateapi.NewControlClient(conn), "c8-poc")
}

func TestListFollowsPagesAndMapsActors(t *testing.T) {
	control, api := start(t)
	later := created.Add(time.Hour)
	control.add("a", ateapi.ActorState_ACTOR_STATE_RUNNING, nil, &later)
	control.add("b", ateapi.ActorState_ACTOR_STATE_SUSPENDED, map[string]string{reconcile.TombstoneLabel: "true"}, nil)
	control.add("c", ateapi.ActorState_ACTOR_STATE_RESUMING, nil, nil)

	actors, err := api.List(context.Background())
	if err != nil {
		t.Fatal(err)
	}

	if len(actors) != 3 || len(control.pageSizes) != 2 || control.listAtespaces[0] != "c8-poc" {
		t.Fatalf("actors=%d pages=%v atespaces=%v", len(actors), control.pageSizes, control.listAtespaces)
	}
	want := reconcile.Actor{Name: "a", UID: "uid-a", Version: 4, Created: created, Updated: later, State: reconcile.StateRunning}
	if actors[0] != want {
		t.Fatalf("a = %+v, want %+v", actors[0], want)
	}
	if !actors[1].Tombstoned || actors[1].State != reconcile.StateSuspended || !actors[1].Updated.Equal(created) {
		t.Fatalf("b = %+v; a missing update time falls back to the create time", actors[1])
	}
	if actors[2].State != reconcile.StateOther {
		t.Fatalf("resuming actor state = %v, want other", actors[2].State)
	}
}

func TestTombstoneSendsTheReadActorWithTheLabelAndRetriesAConflict(t *testing.T) {
	control, api := start(t)
	control.add("a", ateapi.ActorState_ACTOR_STATE_RUNNING, nil, nil)
	control.failUpdates = []codes.Code{codes.Aborted}

	if err := api.Tombstone(context.Background(), "a", "uid-a"); err != nil {
		t.Fatal(err)
	}

	if len(control.updates) != 2 {
		t.Fatalf("updates = %d, want a retry after the conflict", len(control.updates))
	}
	sent := control.updates[1]
	if sent.GetWorkerSelector().GetMatchLabels()[reconcile.TombstoneLabel] != "true" ||
		sent.GetMetadata().GetVersion() != 4 || sent.GetActorTemplate().GetName() != "py312-v1" || sent.GetStatus() != nil {
		t.Fatalf("sent %v", sent)
	}
}

func TestTombstoneLeavesAGoneOrRecreatedActorAlone(t *testing.T) {
	control, api := start(t)
	control.add("a", ateapi.ActorState_ACTOR_STATE_RUNNING, nil, nil)

	if err := api.Tombstone(context.Background(), "a", "uid-other"); err != nil {
		t.Fatal(err)
	}
	if err := api.Tombstone(context.Background(), "missing", "uid"); err != nil {
		t.Fatal(err)
	}
	if len(control.updates) != 0 {
		t.Fatalf("updates = %v", control.updates)
	}
}

func TestSuspendIsSynchronousAndIgnoresAMissingActor(t *testing.T) {
	control, api := start(t)
	control.add("a", ateapi.ActorState_ACTOR_STATE_RUNNING, nil, nil)

	if err := api.Suspend(context.Background(), "a"); err != nil {
		t.Fatal(err)
	}
	if err := api.Suspend(context.Background(), "missing"); err != nil {
		t.Fatal(err)
	}
	if control.suspends[0].GetOptions().GetMode() != ateapi.DurabilityMode_DURABILITY_MODE_SYNCHRONOUS {
		t.Fatalf("mode = %v", control.suspends[0].GetOptions().GetMode())
	}
}

func TestDeleteIsGuardedByUidAndVersion(t *testing.T) {
	control, api := start(t)
	control.add("a", ateapi.ActorState_ACTOR_STATE_SUSPENDED, nil, nil)

	if err := api.Delete(context.Background(), "a", "uid-a", 4); err != nil {
		t.Fatal(err)
	}
	if err := api.Delete(context.Background(), "missing", "uid", 1); err != nil {
		t.Fatal(err)
	}
	options := control.deletes[0].GetOptions()
	if options.GetUid() != "uid-a" || options.GetVersion() != 4 {
		t.Fatalf("options = %v", options)
	}
}
