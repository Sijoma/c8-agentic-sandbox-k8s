// Package substrate implements reconcile.API over the ate-api Control gRPC service.
package substrate

import (
	"context"
	"crypto/tls"
	"fmt"
	"os"
	"strings"
	"time"

	ateapi "go.ate.dev/substrate/api/ateapi/v1"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials"
	"google.golang.org/grpc/status"

	"github.com/Sijoma/c8-agentic-sandbox-k8s/controller/internal/reconcile"
)

const (
	callTimeout    = 30 * time.Second
	suspendTimeout = 2 * time.Minute
	pageSize       = 500
	updateAttempts = 3
)

// API is reconcile.API for one atespace.
type API struct {
	client   ateapi.ControlClient
	atespace string
}

// New returns an API over an existing connection.
func New(client ateapi.ControlClient, atespace string) *API {
	return &API{client: client, atespace: atespace}
}

// Dial connects to ate-api over TLS, authenticating every call with the token file as a bearer token.
func Dial(target string, tlsConfig *tls.Config, tokenFile string) (*grpc.ClientConn, error) {
	return grpc.NewClient(target,
		grpc.WithTransportCredentials(credentials.NewTLS(tlsConfig)),
		grpc.WithPerRPCCredentials(tokenFileCredentials(tokenFile)))
}

// tokenFileCredentials reads the token file on every call, so a rotated projected token is used.
type tokenFileCredentials string

func (t tokenFileCredentials) GetRequestMetadata(context.Context, ...string) (map[string]string, error) {
	token, err := os.ReadFile(string(t))
	if err != nil {
		return nil, fmt.Errorf("read the token file: %w", err)
	}
	return map[string]string{"authorization": "Bearer " + strings.TrimSpace(string(token))}, nil
}

func (tokenFileCredentials) RequireTransportSecurity() bool { return true }

func (a *API) ref(name string) *ateapi.ObjectRef {
	return &ateapi.ObjectRef{Atespace: a.atespace, Name: name}
}

// List returns every actor of the atespace, following the pages.
func (a *API) List(ctx context.Context) ([]reconcile.Actor, error) {
	var actors []reconcile.Actor
	token := ""
	for {
		callCtx, cancel := context.WithTimeout(ctx, callTimeout)
		page, err := a.client.ListActors(callCtx, &ateapi.ListActorsRequest{
			Atespace: a.atespace,
			Options:  &ateapi.ListOptions{PageSize: pageSize, PageToken: token},
		})
		cancel()
		if err != nil {
			return nil, err
		}
		for _, actor := range page.GetActors() {
			actors = append(actors, record(actor))
		}
		if token = page.GetNextPageToken(); token == "" {
			return actors, nil
		}
	}
}

// Suspend suspends with synchronous durability. A missing actor is not an error.
func (a *API) Suspend(ctx context.Context, name string) error {
	ctx, cancel := context.WithTimeout(ctx, suspendTimeout)
	defer cancel()
	_, err := a.client.SuspendActor(ctx, &ateapi.SuspendActorRequest{
		Actor:   a.ref(name),
		Options: &ateapi.SuspendOptions{Mode: ateapi.DurabilityMode_DURABILITY_MODE_SYNCHRONOUS},
	})
	if status.Code(err) == codes.NotFound {
		return nil
	}
	return err
}

// Tombstone sets the tombstone worker selector, sending the version it read so a concurrent update is not
// overwritten, and retrying on a conflict. An actor that is gone or has another uid is left alone.
func (a *API) Tombstone(ctx context.Context, name, uid string) error {
	for attempt := 1; ; attempt++ {
		callCtx, cancel := context.WithTimeout(ctx, callTimeout)
		current, err := a.client.GetActor(callCtx, &ateapi.GetActorRequest{Actor: a.ref(name)})
		cancel()
		if status.Code(err) == codes.NotFound {
			return nil
		}
		if err != nil {
			return err
		}
		if current.GetMetadata().GetUid() != uid {
			return nil
		}
		current.Status = nil
		current.WorkerSelector = &ateapi.Selector{MatchLabels: map[string]string{reconcile.TombstoneLabel: "true"}}
		callCtx, cancel = context.WithTimeout(ctx, callTimeout)
		_, err = a.client.UpdateActor(callCtx, &ateapi.UpdateActorRequest{Actor: current})
		cancel()
		switch code := status.Code(err); {
		case err == nil, code == codes.NotFound:
			return nil
		case (code == codes.Aborted || code == codes.FailedPrecondition) && attempt < updateAttempts:
			continue
		default:
			return err
		}
	}
}

// Delete deletes the actor only if it still has the uid and version the controller read. A missing actor is not an
// error; a changed one is left for the next pass.
func (a *API) Delete(ctx context.Context, name, uid string, version int64) error {
	ctx, cancel := context.WithTimeout(ctx, callTimeout)
	defer cancel()
	_, err := a.client.DeleteActor(ctx, &ateapi.DeleteActorRequest{
		Actor:   a.ref(name),
		Options: &ateapi.DeleteOptions{Uid: uid, Version: version},
	})
	if status.Code(err) == codes.NotFound {
		return nil
	}
	return err
}

func record(actor *ateapi.Actor) reconcile.Actor {
	meta := actor.GetMetadata()
	state := reconcile.StateOther
	switch actor.GetStatus().GetState() {
	case ateapi.ActorState_ACTOR_STATE_RUNNING:
		state = reconcile.StateRunning
	case ateapi.ActorState_ACTOR_STATE_SUSPENDED:
		state = reconcile.StateSuspended
	}
	updated := meta.GetUpdateTime().AsTime()
	if meta.GetUpdateTime() == nil {
		updated = meta.GetCreateTime().AsTime()
	}
	return reconcile.Actor{
		Name:       meta.GetName(),
		UID:        meta.GetUid(),
		Version:    meta.GetVersion(),
		Created:    meta.GetCreateTime().AsTime(),
		Updated:    updated,
		State:      state,
		Tombstoned: actor.GetWorkerSelector().GetMatchLabels()[reconcile.TombstoneLabel] == "true",
	}
}
